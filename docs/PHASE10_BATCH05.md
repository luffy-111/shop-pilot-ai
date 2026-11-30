# Phase 10 Batch 05 Agent RAG 开发与验收

开工分支为 `main`，实际 HEAD 为 `bb0431e2d7cedc2cc6887a009479e25aa5cfc91e`。与授权记录中的 `bc30695ec4cc2848b57dd45827ad26f301b85bbf` 的文件树相同，树 ID 为 `a51d51a63e98e86917d67e5e36c06d8e9b5e54fb`。开工工作区和暂存区均干净。

## 接入方式及授权

- 首版通过 V15 原有 `content` 中的 `知识库：` 或 `知识库:` 明确选择知识问答，例如 `知识库：退货规则是什么？`。使用原 J01 和 AgentWorker、Registry、Provider 及执行资源管理。原有纯销售统计和问候继续走 Phase 09。要求同时计算实时经营指标和解释文档规则的复合问题，应分成两次请求。知识路径仅交付带来源的文档原文。
- Python `KNOWLEDGE_ANSWER_ENABLED` 和 Java `knowledge.answer.enabled` 默认关闭。启用知识问答需双端配套部署、Real Worker、Java 现有 `knowledge.retrieval.enabled` 和 Python 知识服务及来源证明密钥。CHAT Grant 的默认动作集保持原样。只有依既有检索开关签发了 `knowledge.candidates.validate` 的 CHAT Grant 才能检索。INDEX Grant 继续只服务索引入库。
- 模型仅能提出一次 `search_store_knowledge`，参数必须精确等于本次经 P01 核验的知识问题。Top-K 固定为 3，商家、知识库、索引配置和期限来自可信上下文。该路径不暴露 P02 或其他经营工具。首个模型请求只有问题，取得证据后才允许第二次请求。Dense-only、Hybrid 和重排沿用 Batch 03、04 配置。

## 知识上下文、证据不足与引用

入口查询最多 800 个码点。片段按已核验排序处理，以 Unicode 安全边界截取最多 512 UTF-8 字节的原文前缀。最多 3 条、合计 1536 字节正文。按 NFKC 和大小写折叠内容去重，保留首条。字面门禁要求前缀包含规范化主题，允许有限问句后缀并检查 SKU 边界。仅 Top-K 有候选、RRF 得分高、模型自报有把握都不能通过。字面门禁会拒绝部分同义表达，生产相关性和拒答阈值仍需独立评测。

系统指令、用户问题和 `tool` 消息分别传递，正文置于标有 `untrusted_excerpts` 的 JSON 中，仅有临时编号和原文。第二次模型调用前校验消息 JSON 最多 16 KiB，包括为供应商兼容而带回的第一轮工具上下文。第二次不注册工具，只接受严格的 `{"citations":[1]}` 结构。未知、越界、重复、非整数编号或额外字段都失败。空匹配或合法空编号列表生成 Java 固定的证据不足说明，无公开来源。合法编号只决定 Java 原文摘录及来源顺序，自由文本不进入回答。证据绑定和逐字摘录仍无法证明片段语义充分或回答已覆盖问题全部方面。

## 最终证据与 Java 提交

1. 检索、重排及原有 P05 双端证据边界继续适用。模型生成前和有引用的生成结果后，Python 先用 P05 复核，在可信商家和有效尝试下回查完整原文及 HMAC，再用 P05 复核允许结果。每次额外复核受 10 秒及原执行和授权剩余预算共同约束。HMAC 或来源变化使本轮失败。
2. Python 内部成功 done 增加可选 `knowledge` 对象，包含受限工具 ID、原查询、引用原文和索引范围及证明。以 Python→Java 服务凭据计算域 `shoppilot.knowledge-finish.v1` 的 HMAC，字段使用带长度的 UTF-8 编码，绑定执行、会话和 request ID。知识历史单独限制为一次工具提议及至多一次选择引用的模型调用。原有销售和问候终帧不携带该对象。通过跨语言 fixtures 验证字节、签名、阶段及空证据历史。知识内容不通过内部 delta 或 sources 帧。
3. Java 完整 EOF 后核验签名及 V003 为空。Finish 锁定会话和执行后，读取实际 USER 消息、按原 Redis 授权摘要复核相同执行及登录态，按商家和 ID 锁定 READY 文档。重新核查当前尝试、配置、UUIDv5 范围并使用 Java 文件名，写入前再查 CHAT Grant。SQL 行锁将文档状态约束保持到事务结束。Qdrant 最新证明为 Python 最后回查时点，Redis 授权为 Java 最后核验时点。跨存储之间无共同提交时钟。
4. 同一事务保存 ASSISTANT 正文、V14 五字段来源快照、脱敏知识工具摘要、用量、会话序号和执行终态。摘要的 `hit_count` 表示最终随回答交付的来源数，不持久化未引用片段或内部证明。V16 继续提供终态及助手消息定位。COMMIT UNKNOWN 的原独立核验已比较正文和来源快照。只有确认提交后才发公开 `sources`、`delta`、`done`。无公开协议字段、数据库结构或 P02/V003 契约变更。

## 历史离线验收

以下普通测试、定向测试、跨语言 fixtures、原始命令、日志和 JUnit 归档于本机临时目录 `shoppilot-b05-offline-71b890`。真实验收开工时核对累计 33 个文件指纹，全部一致。收尾增量为三个测试夹具及验收文档，生产文件保持离线验收指纹。

| 检查 | 结果 | 退出码 |
|---|---|---:|
| Python 普通全量 | 4641 通过 | 0 |
| Python RAG 及相关定向，包含普通全量中的 39 项新增用例 | 498 通过 | 0 |
| Java 普通全量，包含 16 项新增用例 | 2277 通过 | 0 |
| 变更文件 Ruff、知识模块严格 mypy、uv 离线锁文件、Git Diff | 通过 | 0 |
| 扩展严格 mypy | 基线 134 项，当前 133 项，新增 0 | 基线对比 0 |
| 全仓 Ruff | 旧 `tests/test_j01.py:9` 的两项 `F401` | 1 |

最终 JUnit 均为 0 失败、0 错误、0 跳过。离线复验覆盖真实 Worker 与 HTTP 替身的 Dense、Hybrid、重排链路，伪造工具参数、无关检索、无效引用、上下文超限、模型期间撤权和 HMAC 篡改。Java 复验涵盖同一 Python SSE 样本、当前文档与 Grant、提交成功、事务回滚、COMMIT UNKNOWN、来源快照一致性和公开事件顺序。Phase 09 既有普通用例继续通过。

## 真实隔离端到端验收

2026-11-30 使用正式 Java Spring Boot 和 Python Uvicorn，MySQL 8.0.46 专用 `shop_pilot_auth_test`、UTC 会话、Redis DB 15、Qdrant v1.20.2 及独立文件目录。测试复用 `KnowledgeIngestionHttpIT#publicRagCommitsVerifiedAnswerAndSources`。四种模式均使用聊天、Embedding 和重排 HTTP 替身。

| 模式 | 结果 | 退出码 | 归档标识 |
|---|---|---:|---|
| Dense-only | 1/1 | 0 | `dense-171730-094` |
| Hybrid RRF | 1/1 | 0 | `hybrid-172623-182` |
| Hybrid RRF + 重排及故障矩阵 | 1/1 | 0 | `rerank-172652-745` |
| 知识功能关闭 | 1/1 | 0 | `closed-172639-239` |

- V01 登录、V17/J02 入库及 READY、V15/J01、P01/P05、Finish 和 V14/V16 走真实 HTTP 和存储。两商家的同标识 Point 仍彼此隔离，两份相似退货规则各自返回本店来源。无知识授权、四动作 CHAT Grant 和 INDEX Grant 无法取得候选正文。旧尝试、非 READY 及错误配置候选失效，伪造 Point ID 和篡改 HMAC 正文均失败。
- 文档中的恶意指令作为知识内容测试。模型只能选合法编号，拒绝重复、越界和夹带自由文本的引用输出。生成期间撤权在 Python 复核拦截，提交前失效在 Java 最终事务拦截。销售对照经 P02 和 V003 返回 `0.00 CNY`、`PAID_AT_GROSS`，关闭模式保持问候。
- 事务屏障内执行仍为 RUNNING，ASSISTANT 不可见，SSE 无 `sources`、`delta` 或 `done`。解除后按顺序发布，V14 助手正文和来源与 SSE 一致，V16 终态及助手 ID 与已提交结果一致。事务回滚及 COMMIT UNKNOWN 通过 Spring 事务探针注入。提交证据可独立查实时允许发布，确认不可用时 SSE 无成功正文及来源。V14/V16 仍反映实际 SQL 提交。此次 RAG 探针未模拟 MySQL 线级断链。
- 检验模型超时、生成期取消和 SSE 客户端先关闭。正式 Runtime 取消传播至 Python，执行收敛为 INTERRUPTED，且无助手消息。断流与 Finish 的竞争用真实数据库读取核对最终终态。首次 Hybrid 的业务断言通过，夹具误把未启用的重排客户端当成应关闭的客户端，进程退出断言失败。按真实开关修正夹具后复验通过，原失败归档保留。

## 真实 Qwen RAG 冒烟

使用正式 `QwenProvider` 和 `qwen3.7-plus`，仅发送人工构造的合成问题和经核验的合成片段。真实基础设施和上述事务门禁继续适用，Embedding 与重排仍使用 HTTP 替身。JUnit 1/1、0 失败、0 错误、0 跳过，Maven 退出码 0，归档标识为 `live-172728-101`。

| 合成问题 | 实际 Chat 首写 | 输入 Token | 输出 Token | SSE 和 V14/V16 |
|---|---:|---:|---:|---|
| 退货规则是什么？ | 2 | 485 | 35 | 知识工具后选中合法编号，提交「七天内退货」原文和 1 条来源 |
| SKU-431 | 2 | 488 | 36 | 知识工具后选中合法编号，提交「虚构展台」原文和 1 条来源 |
| 航天退税审批细则是什么？ | 1 | 336 | 31 | 知识工具后无足够证据，提交固定说明和空来源 |

5 次首写均收到 HTTP 200，供应商报告合计输入 1309、输出 102、总计 1411 Token。请求前合计预留 12,871 Token，单次最多输出 768 Token，未重试。以输入 ¥2／百万 Token、输出 ¥8／百万 Token 的目录价折算约 ¥0.003434，实际账单未取得。Batch 02 的真实 Embedding 及 Batch 04 的真实 Reranker 各有独立验收记录。全真实 Provider 联合链路和真实检索质量评估尚待验证。 [千问官方模型价格](https://platform.qianwenai.com/docs/models/qwen3-7-plus)

## APIFox 手工验收收尾

归档日期为 2026-11-30。以下是负责人提供的 APIFox 截图结果摘要。本次仅核对源码和归档，未取得截图原图，未重发请求，也未直接查询这些业务记录。

| 场景 | 负责人报告的观察结果 |
|---|---|
| 文档上传 | HTTP 201，`document_id=1`，`READY`，`index_attempt=1`，`chunk_count=1` |
| 文档列表 | 使用 FAILED 筛选返回空列表 |
| 文档详情 | HTTP 200，与上传完成后的状态一致 |
| READY 文档重索引 | HTTP 409，`DOCUMENT_STATE_CONFLICT` |
| 知识问答 Execution 12 | `SUCCEEDED`，7641 ms，输入 690、输出 309 Token，`persisted=true` |
| 知识问答 Execution 13 | 引用了 `document_id=1` 的 `退货规则.md`，回答带有原文证据 |
| 无关问题 Execution 14 | `SUCCEEDED`，2871 ms，输入 334、输出 86 Token，返回固定证据不足说明，无 `sources` 事件，`persisted=true` |
| 幂等保护 | 重复请求及同一幂等键提交不同内容的冲突保护符合预期，摘要未提供具体响应码 |
| 无前缀问题 Execution 15 | 「退货规则是什么？」返回 `PARAM_INVALID`，`FAILED`，44 ms，Token 为 `null`，无 ASSISTANT 消息，`persisted=true` |

### Execution 15 源码定位

1. [AgentWorker.run](../agent-python/app/workers/agent_worker.py#L150) 使用 P01 核验后的问题。只有知识检索器已装配且问题以 `知识库：` 或 `知识库:` 开头时，才进入知识问答路由。命中后在创建模型资源前检查 `knowledge.candidates.validate` 授权。
2. 无前缀时，默认 `rules` 模式先调用 `_rules_interval`。[sales_intent](../agent-python/app/workers/sales_summary_tool.py#L90) 将「退货」匹配为当前销售统计不支持的指标。[`_rules_interval`](../agent-python/app/workers/agent_worker.py#L261) 随即抛出 `UNSUPPORTED_INTENT`。模型 Provider、知识检索和 P02 都尚未调用。
3. [AgentStreamFailed](../agent-python/app/execution/execution_orchestrator.py#L36) 将该异常映射为 `PARAM_INVALID`。手工结果中的 Token 空值和无 ASSISTANT 与此路径一致。`persisted=true` 表示失败终态已持久化。结论来自源码和负责人提供的结果，未取得 Execution 15 的服务端分支日志。

### 证据范围

- **本轮手工覆盖**包括文档生命周期功能、引用、有据结果、无据说明、无前缀拒绝和幂等保护。
- **历史自动化证据**仍由本页前述离线、真实隔离端到端及真实 Qwen 冒烟章节分别记录。本轮未重跑。历史真实 Qwen 冒烟中的 Embedding 和重排使用 HTTP 替身，Batch 02 和 Batch 04 的真实供应商证据各自独立。
- **本轮未验证**全真实 Provider 联合链路、真实检索质量和拒答阈值、生产正文出站、旧索引切换、跨主机共享目录权限及生产容量。无前缀问答、主动澄清和多轮上下文登记于 [Phase 11 计划](PHASE11_AGENT_PLAN.md)。

## 清理与生产启用条件

- 历史隔离自动化验收每组前后 11 张表业务行数基线、UTC、既有 V003 索引和专用库连接数检查均一致。Redis DB 15 回到 0 键，临时 Qdrant Collection 删除。最终 Python 退出码为 0，Registry 活动槽、待处理任务、未确认资源均为 0。Java 和 Hikari 正常退出。测试共享目录及两份临时 DPAPI 文件已清理。原始命令、JUnit、退出码、存储快照、请求账本、清理记录和 SHA-256 归档于本机临时目录 `shoppilot-b05-closeout-6f922c`。本次 APIFox 收尾保留开发环境的文档及向量。
- 工程首版保留显式知识库前缀、严格引用选择和原文摘录。后续质量工作包括自然语言知识意图路由、带证据约束的自然语言作答、结构化经营工具协同、真实检索相关性及拒答评估。
- 生产前需要全真实 Provider 联合验证、正文出站授权、跨主机共享目录权限核验、旧索引按当前配置和来源证明受控重建与切换，以及生产负载、容量和资源评估。知识问答、混合检索及重排继续默认关闭。既有索引及原件不自动迁移。

## 最终判定

| 项目 | 判定 |
|---|---|
| Batch 05 IMPLEMENTATION | PASS |
| Batch 05 OFFLINE | PASS |
| Batch 05 REAL ISOLATED E2E | PASS |
| Batch 05 REAL QWEN RAG | PASS |
| Phase 10 APIFox 手工验收 | 已按负责人报告收尾，无前缀限制登记至 Phase 11 |
| Phase 10 ENGINEERING | CLOSED |
| Phase 10 PRODUCTION READINESS | NOT_READY |
