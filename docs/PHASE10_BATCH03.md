# Phase 10 Batch 03 有证据的稠密检索

实际开工 HEAD 为 `222d5474f5e8a5437d3306e2681b7551739489a4`，文件树与获批的 `795b53f52a3cf64ddd2d9e6e78f5db07909021ec` 相同。开工时工作区和暂存区均干净。

Batch 03 已完成实现、离线验收和真实隔离基础设施联调。Batch 04 已满足开发准入条件。

## Java 权威证据

- P05 采用已有内部路径、服务凭据和 CHAT Grant。默认关闭。显式启用 `knowledge.retrieval.enabled=true` 后，新 CHAT Grant 增加 `knowledge.candidates.validate`。未带该动作的 Grant 不获权限。P05 校验原 Request ID、用户、商家、会话、执行状态和有效期限。
- 服务端按可信商家、READY 状态和文档 ID 批量读取元数据。当前配置同时核对 Collection、Embedding 提供方、模型、维度和落库的 `index_config_id`。该标识由 Java 在 READY 条件更新时写入已有的 `chunking_config`，保留 J02 响应形状和原切分字段。
- Java 按商家逻辑知识库、文档 ID、版本 1、当前尝试、配置和有效片段序号重算既有 UUIDv5。拒绝项只回显输入标识及 `NOT_AVAILABLE`，成功项返回 Java 权威文件名、索引尝试和配置。读库后再次确认 Grant 未失效。MySQL 没有逐片段正文或页码记录。

## Python 检索和来源边界

1. 使用 J01 经 P01 核验的上下文、原 CHAT Grant 和查询文本。仅允许非空的 800 个 Unicode 码点以内的查询，Top-K 默认 5，上限为 10 和适配器配置中的较小值。
2. 调用已冻结的 `text-embedding-v4` 生成 1024 维查询向量。Qdrant 使用同一配置的 Cosine 稠密向量。首次仅读取候选标识和定位所需的结构字段，强制商家及配置等值过滤。
3. 候选按分数降序、同分按片段 UUID 升序排列并去重。Python 用受限 P05 响应核对完整允许／拒绝分区，过滤失权、过时或异配置候选。响应失配和依赖故障中止检索，合法无匹配返回空结果。
4. 获准后按可信商家、知识库、文档、版本、Java 返回的当前尝试及片段 ID 回查。文档切片写入时用独立 HMAC-SHA256 来源证明绑定 Collection、点 ID、正文及定位字段。回查校验正文和位置，文件名取自 Java。回查后的 P05 复核若发现权限、文档状态或授权证据变化，该片段不进入结果。
5. 内部结果包含类型化来源、非可信指令正文和分数。正文无法改变系统指令或工具权限。单次 P05 最多 5 秒，整个 Python 检索最多 15 秒且受原授权和执行期限约束。生命周期复用 Batch 02 的 HTTP 客户端，取消继续向上传播。

## 启用和兼容性

Java 使用与入库一致的 `knowledge.index.collection` 和 `knowledge.index.config-id`。Python 在 Batch 02 知识服务生命周期中读取同一 Qdrant 配置。要建立可检索的索引和内部检索器，需通过安全环境注入独立的 `KNOWLEDGE_SOURCE_PROOF_KEY`，使用 32 字节随机量的 43 个 base64url 字符形式，写入与读取使用同一密钥。无需表结构变更。启用 P05 不注册公开接口、Agent 工具或 SSE 来源。

已有 Batch 02 索引缺少已落库配置标识或来源证明时默认拒绝。既有 READY 文档的迁移单独跟踪，须从获准原件重建并核对新 Point、来源证明和 Java 权威元数据，再切换 Java/Python 的生效配置。重建或切换核验失败时继续拒绝旧证据，保留原件和原索引。具体迁移、回滚和密钥轮换流程尚未冻结，是生产启用约束。本轮只使用新入库的合成文档。

## 验收

普通测试使用替身 Embedding、Spring MVC、MyBatis SQL 绑定检查以及 Qdrant SDK 的离线 REST 替身。双端按同一 P05 信封和跨语言确定性 UUID 验证。

| 项目 | 结果 |
|---|---|
| Batch 03 IMPLEMENTATION | PASS |
| Batch 03 OFFLINE | PASS |
| Batch 03 REAL ISOLATED INTEGRATION | PASS |
| Batch 04 | READY，等待负责人启动 |

| 本轮检查 | 结果 | 退出码 |
|---|---|---:|
| Python 普通全量 | 4530 通过，0 失败、错误或跳过。验收模块子集 102 项，其中 29 项新增检索用例 | 0 |
| Java 普通全量 | 2261 通过，0 失败、错误或跳过。P05、授权与入库相关子集 67 项 | 0 |
| 相关 Ruff、5 个模块的严格 mypy、uv 离线锁文件、Git Diff | 通过 | 0 |
| 将 `app/schemas.py` 加入严格 mypy 的扩展范围 | 当前和开工版本均有相同的两项既有诊断，新增 0 | 1 |

执行命令为 `python -B -m pytest -p no:cacheprovider` 和 `mvn -o -ntp -B '-DargLine=-Djdk.httpclient.disableRetryConnect=true -Djdk.httpclient.enableAllMethodRetry=false' test`。首轮 Java 定向命令漏带仓库要求的 JDK 17 启动参数，导致 10 项上下文加载错误。补齐参数后的全量测试与 JUnit 均无错误。命令、原始日志、JUnit XML、退出码和文件 SHA-256 保存在本机临时目录 `shoppilot-phase10-batch03-d482ade4`。

### 真实隔离基础设施联调

2026-11-30 使用 Spring Boot、FastAPI、MySQL 8.0.46 的 `shop_pilot_auth_test`（UTC）、Redis DB 15、回环 Qdrant 1.20.2 和独立共享目录。Embedding 使用仅限合成文本的 HTTP 替身。付费 Embedding、聊天和重排调用均为 0。复用了 Batch 02 验收夹具，联调改动限测试与文档。

| 验收场景 | 实测结果 |
|---|---|
| 正式检索路径 | 两个合成商家分别经 V17、INDEX/P01/J02 入库到 READY。Java Start 签发带知识动作的 CHAT Grant，Python 通过真实 P01 取得身份，查询 Qdrant 后调用真实 P05 两次，回查的文件名、片段 ID、尝试、配置、正文摘要及 Markdown 的空页码和标题均符合预期 |
| 租户与授权 | 相同内容和向量的商家各自只返回自己的文档。Qdrant 另用相同文档 ID 和相同 Chunk 序号核对归属。伪造商家 Header 未扩大范围。缺 Grant、旧四动作 CHAT Grant 和 INDEX Grant 均被拒绝 |
| 索引与来源 | 真实 MySQL 的 PROCESSING、FAILED、配置缺失或不匹配均无命中。Qdrant 同时存在两个尝试时，Java 只允许当前尝试。伪造 Point ID、缺 HMAC、正文或页码被篡改均未产生可信结果 |
| 检索途中撤权 | 测试通过管道暂停在已完成正文回查的位置，将本轮文档改为 FAILED，再放行最终 P05。两个 P05 请求实际执行，已读正文的候选最终被剔除。该结果证明最终核验时点的有效性 |
| 故障与关闭 | 注入 Qdrant 连接故障、P05 503／非法响应／读取超时、非法向量和任务取消均按预期拒绝或传播取消。P05 和 Embedding 测试客户端已关闭，Qdrant REST 退出时确认关闭，Registry 活动名额、挂起任务、未确认资源均为 0 |

最终 Maven Failsafe 为 1 通过、0 失败、0 错误、0 跳过，退出码 0。首轮夹具在已有 RUNNING 执行的会话中再次 Start，被既有执行规则拒绝，退出码 1。改用独立测试会话后通过。复用历史离线全量结果，本轮只运行真实隔离用例和验收夹具的 Ruff。

MySQL 11 张表的行数前后均为 0，Redis DB 15 前后均为 0 键。两轮各自的临时 Collection 与共享文件目录已删除，临时 DPAPI 凭据已清理，验收客户端和进程均已退出。命令、两轮日志、JUnit、退出码、清理结果及文件指纹位于本机临时目录 `shoppilot-b03-integration-7bd19c25`。
