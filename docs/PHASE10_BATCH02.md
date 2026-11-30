# Phase 10 Batch 02 知识入库开发与验收

开工基线 `a79e958a352572d64eb9fddcb7e67cc43ede8350`。Batch 01 真实 Qdrant 验收已独立关闭。本批范围为 Java V17–V20、内部 INDEX P01 与 Python J02 的开发和隔离验收。

最终状态为 **CLOSED**。离线、隔离入库和真实 Embedding 三项验收均通过。Batch 03 已满足开发准入条件。

## 实现

- Java 从已有登录态取得商家身份，管理不可变原件、SHA-256、文档列表、详情和重索引。文档由同一商家授权用户共享，跨商家查询返回 404。每商家的逻辑知识库标识派生自商家 ID，文档版本固定为 1，重索引严格递增尝试号。
- 上传后先提交 `PROCESSING`，再签发与现有 CHAT 授权分离的短时 INDEX Grant。内部 P01 能区分 CHAT 与 INDEX 请求，INDEX 需具备服务身份、当前文档/尝试及活跃登录态。Redis 以条件脚本消费一次性授权。原始凭据不进入公开视图。
- Python 以 Java 签出的大小、摘要、配置和时间边界核对共享卷文件。Markdown 和可提取文本 PDF 支持有界切分。PDF 由无凭据子进程处理并在取消时回收，Linux 子进程额外使用 OS CPU 和地址空间限额。Windows 离线验证使用解析器限额与父进程截止时间。
- J02 验证 Embedding 的批次顺序、数目、维度和有效浮点数，再按租户、文档配置及索引尝试写入 Qdrant。正文作为片段 Payload 写入，稠密检索投影继续只返回受控元数据。J02 核对实际可见的片段 ID 和受限检索结果后返回完成信号。Java 复核身份、当前尝试、配置与截止时间，并条件提交 `READY`。失败保留原件及脱敏稳定错误。
- V20 只允许对匹配的失败尝试重试。已有已停止证据时，新 Grant 仅为同商家、文档及同配置旧尝试附加清理授权。旧数据删除并回查后，才写新尝试。网络超时、提交结果不明或 Redis 证据丢失阻止盲目重索引。停止证明有效期为 7 天。V20 遇到逾期 `PROCESSING` 时可将其条件收敛为 `FAILED`，仍不给予停止证明。恢复旧写入不明的文档需人工查证。

## 接入配置

默认关闭知识入库。Java 使用 `knowledge.index.enabled`、`knowledge.index.collection`、`knowledge.index.config-id` 和 `knowledge.storage.root`。Python 使用 [知识入库环境示例](../agent-python/.env.knowledge.example)。两端必须显式使用同一个已核验的 Collection 和配置标识，原件根目录指向同一共享卷并仅给 Python 读权限。Python 在显式启用且配置完整时才注册 J02，启动时核对已有 Collection，不在请求路径创建或改写 Schema。Java 的 INDEX P01 分支使用内部 `X-ShopPilot-Index-Context: 1`。

冻结千问按量付费 OpenAI 兼容接口 `https://maas.qianwenaiapi.com/compatible-mode/v1/embeddings`、模型 `text-embedding-v4`、`dimensions=1024` 和 `encoding_format=float`。Qdrant 命名稠密向量 `dense` 使用 Cosine，项目每批最多 8 条。普通在线输入目录价为 ¥0.50／百万 Token。真实商家正文出站仍须单独批准。 [平台接口](https://platform.qianwenai.com/docs/api-reference/text-embedding/openai-embedding) · [官方模型与价格](https://platform.qianwenai.com/docs/models/text-embedding-v4)

在 [既有 J02 与 P01 草案](API.md#j02-同步处理知识文档--post-internalv1knowledgeindex) 基础上，本批的 INDEX 上下文固定携带 `index_config.index_config_id` 和可空的 `cleanup_attempt`。J02 返回当前文档、尝试和 `write_stopped`。只有 Java 验证受信响应与原请求匹配，并确认旧写入已停止后才记重试凭证。网络断开、超时和非法回包不产生停止凭证。现有物理列和兼容字段 `milvus_collection` 保存 Qdrant Collection 名。

## 验收边界

离线测试使用合成原件、服务替身及模拟 Qdrant REST。隔离 HTTP 验收通过真实 MySQL、Redis 和 Qdrant 验证跨服务链路，Embedding 由 HTTP 替身提供。本批共享目录采用本机隔离目录，跨主机 VM 挂载权限须在部署时复核。Batch 03 的 P05 扩展、知识检索与公开来源发布继续分批。

### 离线结果

| 验证 | 结果 | 退出码 |
|---|---|---:|
| Python 知识入库、Qdrant 适配及应用回归 | 73 通过，0 失败、错误或跳过 | 0 |
| Python 全量 | 4501 通过，0 失败、错误或跳过 | 0 |
| Java 入库服务、INDEX 授权、P01 分流及 J02 回环专项 | 12 通过，0 失败、错误或跳过 | 0 |
| Java 普通全量 | 2245 通过，0 失败、错误或跳过，随后新增的 4 个回环断言在专项中验证 | 0 |
| 本批 Python Ruff、4 个入库/存储模块的严格 mypy、uv 锁文件及依赖冲突检查 | 通过 | 0 |

验收输出位于本机临时目录 `shoppilot-phase10-batch02-a79e958`。Python 保留日志、JUnit XML 和退出码，Java 保留 Maven 输出、退出码及 `backend-java/target/surefire-reports` 报告。Python 使用项目虚拟环境的 `python -m pytest`，Java 使用 `mvn -o -B -ntp test`，其中定向范围为 `-Dtest=Knowledge*Tests`。离线结果可以进入独立环境验收评审，尚不用于生产放行或 Batch 03 准入。

### 隔离 HTTP 验收

| 验证 | 本轮结果 |
|---|---|
| Java V17–V20、INDEX P01、Python 正式 Uvicorn J02 | PASS。独立数据库连接在 Embedding 请求暂停时读到 `PROCESSING`，原件与上传字节和 SHA-256 一致。确认当前尝试写入、实际可见后才读到 `READY`，列表与详情一致 |
| Qdrant 1.20.2 与 qdrant-client 1.20.0 | PASS。两商家各自对同名、同内容合成文档按 8＋2 切片写入，实际读回各 10 个确定性 Point。独立向量夹具使用完全相同的文档 ID 和片段序号，检索、按 ID 回查和按尝试删除均隔离 |
| 权限与失败 | PASS。跨租户详情 404，错误服务身份、缺失/无效 Grant、有效 Grant 的错尝试请求全部拒绝。非法或超限文件、摘要不匹配、注入的 Embedding 和 Qdrant 写入失败，以及实际仅写入部分 Point 的场景均未进入 `READY` |
| 重索引 | PASS。终止已确认的失败尝试可递增到 2，部分写入的旧 Point 在重试前删除。错尝试和迟到旧状态更新被拒绝。未确认写入停止时重索引返回冲突，尝试号保留为 1 |
| 资源与数据 | PASS。MySQL 8.0.46 的 `shop_pilot_auth_test` 在 UTC 会话中验收，11 张表前后均为 0 行，Redis DB 15 前后均为 0 键。本轮 Collection 和共享目录清除，Python 正常退出，Registry 活动名额、待办任务和未确认资源均为 0 |

本轮 Python 定向 73 项、Java 定向 12 项和隔离 HTTP 1 项均通过，失败、错误、跳过和退出码均为 0。Ruff、4 个入库/存储模块的严格 mypy 和离线 uv 锁文件检查均通过。实际运行 `mvn -B -ntp -o -Pauth-integration -Dtest=Knowledge*Tests -Dit.test=KnowledgeIngestionHttpIT test failsafe:integration-test failsafe:verify`。首轮直连探针返回 400，固定测试客户端为 HTTP/1.1 后通过。原始失败与通过的日志、JUnit XML、退出码和文件指纹分别留存于本机临时目录 `shoppilot-phase10-b02-integration-11d6dbac`。独立收尾检查的测试账号连接数和本批前缀的 Collection 数均为 0。

### 真实 Embedding

2026-11-30 使用正式 Python Provider、项目 Qdrant 适配器和临时 Collection 完成真实验收，退出码为 0。首个成功请求同时验证了模型调用权限。

| 阶段 | 输入 | HTTP | 返回向量 | 供应商输入 Token | 耗时 |
|---|---:|---:|---|---:|---:|
| 文档向量 | 4 条合成文档 | 200 | 4 × 1024 | 73 | 391 ms |
| 查询向量 | 2 条合成查询 | 200 | 2 × 1024 | 25 | 453 ms |

所有向量均为有限数值，按响应索引恢复输入顺序。实际写入并回查 4 个文档 Point，文档 Payload 和 Cosine 归一化后的向量均符合预期。确认回查成功后才发送查询请求。两条查询均在对应租户及文档尝试范围内命中预期文档的首位，相似度分别为 0.7408627 和 0.6877376，命中 Point 再次回查一致。

两次请求未重试，供应商共返回 98 个输入 Token。按公开目录价折算为 ¥0.000049，实际结算金额未取得。验收后已删除 Point 并确认临时 Collection 不存在，Embedding 与 Qdrant 客户端正常关闭，Python 进程已退出，两份本轮 DPAPI 凭据均已删除。原始结果、退出码及 SHA-256 保存在本机临时目录 `shoppilot-b02-live-a40818d8`。本轮复用此前通过的离线和隔离 HTTP 结果。
