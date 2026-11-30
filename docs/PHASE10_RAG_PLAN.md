# Phase 10 RAG 开发计划

负责人已批准 Batch 01 及 Qdrant 固定版本。实际部署与验收见 [Batch 01 记录](PHASE10_BATCH01.md)。现行设计见 [ADR-01](adr/ADR-01-qdrant-vector-database.md)和[架构第 7 节](ARCHITECTURE.md#7-rag-执行流程)。经营查询继续使用 Phase 09 授权、P02 权威回执与 Finish 提交机制。

Batch 01 离线和真实 Qdrant 验收已通过，历史负载峰值记为 `NOT_COLLECTED`。Batch 02 的离线、隔离 HTTP 入库和真实 Embedding 验收均已通过并关闭。Batch 03 有证据稠密检索已通过离线和真实隔离基础设施联调并关闭。Batch 04 混合索引、原生 RRF、重排及最终权威核验已通过离线、真实隔离基础设施和一次真实 `qwen3-rerank` 冒烟并关闭。Batch 05 知识问答及提交后公开来源已通过真实隔离及真实 Qwen 合成样本冒烟，Phase 10 工程阶段关闭。生产启用仍待验证全真实 Provider 联合链路、检索质量、旧索引切换、正文出站、共享目录权限及资源容量。知识问答、混合检索和重排保持默认关闭。详见 [Batch 04 开发与验收](PHASE10_BATCH04.md)及 [Batch 05 开发与验收](PHASE10_BATCH05.md)。

APIFox 手工验收已按负责人结果归档，覆盖文档、引用、证据不足及幂等保护。无前缀退货规则问题仍被规则路径拒绝，已登记至 [Phase 11 自然语言理解与统一 Agent 编排](PHASE11_AGENT_PLAN.md)。Phase 10 保持 `ENGINEERING CLOSED` 与 `PRODUCTION NOT_READY`。手工验收范围和历史自动化证据见 [Batch 05 验收记录](PHASE10_BATCH05.md#apifox-手工验收收尾)。

## 仓库盘点与改动边界

| 分类 | 盘点结果 | 后续处置 |
|---|---|---|
| 现行规范和长期上下文 | `AGENTS.md`、`README.md`、`docs/REQUIREMENTS.md`、`docs/ARCHITECTURE.md`、`docs/API.md`、`docs/DATABASE.md` | 本轮同步 Qdrant 设计、技术边界、SDK 建议及兼容说明 |
| 历史记录 | `agent-python/README.md`、`docs/V15-B_CONTRACT.md` 以及设计文档的历史版本记录 | 保留测试环境、旧选型及历史证据 |
| 已存在的公共错误契约 | Python `app/transport/sse_encoder.py` 的 `MILVUS_UNAVAILABLE` 白名单，Java `ErrorCode.java` 对应 503 与 `EventValidatorTests.java`、`InfrastructureMvcTests.java` | 新 Qdrant 适配器将不可用映射到现有兼容错误码，日志仅写脱敏的 Qdrant 故障类别。无需改旧枚举、公开 SSE 或冻结测试 |
| 物理元数据 | `V001__initial_schema.sql` 中的 `knowledge_document.milvus_collection` 及 READY CHECK，已有 `ChatMessageMapper` 查询文档显示名 | 保留迁移及现有查询。在将来的知识模块使用中立 collection 属性，显式映射旧列和已有 J02/P01 INDEX 草案的旧键。只有由 Qdrant 实际配置重建并核验的索引才可用于 RAG |
| SDK 与配置 | ADR 盘点时无 Milvus 连接器及 SDK。Batch 01 在 Python 依赖和锁文件固定 Qdrant SDK，并提供独立部署配置及异步适配器 | Batch 02 以后的知识模块显式接入适配器。Java 无需向量 SDK |
| 知识 API 与编排 | V17–V20、J02、INDEX 扩展、P05 及 Python 知识检索工具为设计范围 | 未来按批次实现授权、索引、候选验证和 RAG 工具。P01 CHAT、P02、公开 V15 及既有 Finish 的经营契约保持。无迁移计划 |

## 关键边界

- **双端证据。** Java 以当前授权范围和文档状态决定可用性。Python 用同一个可信租户值执行 Qdrant 查询、P05 后回查和删除。检索首次只请求筛选所需的最少标识，P05 通过后再取正文。请求、响应中的点、允许列表及回读结果按文档、片段、尝试与配置连接，未知、重复、跨租户、失败和超期证据安全拒绝。
- **尝试隔离。** 旧写入者确知停止后才开始同一文档重索引。当前尝试号参与 point ID、写入范围和 READY 条件更新。P05 用可信的当前尝试号拒绝迟到 point，Python 将权威尝试号用于回查。最终发布前重新验证候选权限及状态。后续需要在现有 Finish 来源提交边界内核对当前商家、文档状态及索引尝试，RAG 文件级契约获批前不开放成功发布。历史引用继续遵循既有消息与源文件访问规则。
- **Prompt Injection。** 上传文件、OCR/解析结果、文档片段和用户问题均作为不可信数据。仅将核验且有长度上限的引用上下文送入重排或生成。引用由受控检索结果生成并绑定文档 ID、片段 ID 和真实位置。候选中的伪造指令、引文、外部 URL、权限和工具参数不得参与授权或资源选择。未经批准不得将文档正文发送给外部模型或重排服务。
- **故障与恢复。** 缺权限、超时、Qdrant 不可用、Schema 不符与无证据均在各自分支收敛，依赖错误不转成空命中。不复用上一轮的授权、旧尝试片段或无过滤缓存。模型未得到可用资料时不能宣称来自商家文档。用精确范围核验删除、失败重试、重启及恢复，保留未确认关闭任务所有权。

## 批次与验收

| 批次 | 工作范围 | 验收条件 |
|---|---|---|
| 01 Qdrant 基础 | 固定版本、独立单节点部署与 Python REST 适配器。定义 collection、Payload、Point ID 和可信过滤构造。用合成 vectors 与假授权注入验证 | 固定镜像与锁文件可复现。Python 3.11 实测握手、异步超时及关闭。A/B 租户的搜索、分页、回查、重试、写入覆盖与删除均隔离。Schema 错误拒绝，重启后数据可查。记录共享 VM 资源占用 |
| 02 知识入库 | 新增 Java 文档元数据和 INDEX 授权、Python J02 提取切分、Embedding、尝试内写入与可见性对账 | 仅获权文件可索引。验证文件边界、原文件摘要、维度、写入可见性、旧尝试与超时失败。READY 条件更新和清理只影响本商家及当前授权尝试 |
| 03 有证据检索 | 实现 P05、稠密检索、Python 来源回查及有界内部证据输出 | 异租户、伪造标识、过期或非 READY 文档、旧尝试、校验不可用均无法取得证据。保留原经营路径及既有授权负例。正式模型工具和公开引用接线留至 Batch 05 |
| 04 混合检索与重排 | `knowledge-hybrid-v1` 同一 Point 保存两种向量，使用 `zh-lexical-v1` 词法编码、Qdrant 原生等权 RRF `k=60` 和已获准的 `qwen3-rerank`。每路上限 20、融合上限 40、重排上限 16。旧文档使用新配置重新索引后再切换 | 真实隔离链路通过。小样本比较记录在 Batch 04 验收文档。保持外部重排默认关闭，启用后的故障中止本次检索，最终返回前复核授权和来源 |
| 05 Agent RAG 与隔离端到端验收 | 通过原 Agent 的知识工具检索、选择有据原文、核验引用后提交 ASSISTANT 和来源，V15 提交后发布 | 真实隔离 E2E 与真实 Qwen 冒烟均通过。回归原 V15、P02、V003 和 Finish，并核对失败收敛与资源清理。生产旧索引重建和全真实 Provider 联合验收仍待完成 |

## Batch 01 准入条件

1. Batch 01 范围、`qdrant/qdrant:v1.20.2`、`qdrant-client==1.20.0`、独立卷及 REST 回环加 SSH 转发已批准。实际部署前确认 VM 平台、可用磁盘、内存余量及所属 Docker 命名空间。
2. P05 扩展设计已批准，随 Batch 03 实施。保持原请求、授权和拒绝语义，允许项提供 Java 权威的 `index_attempt` 和配置标识。Python 据此回查，并与向量 Payload 的 `index_config_id` 核对。缺权威证据时不向模型或前端发布知识片段。
3. 确认商家 ID 编码、确定性点 ID 规范、Payload 字段与强制过滤验收用例。Batch 01 可用合成维度并明确测试 collection 与正式 collection 隔离。真实 Embedding 模型、维度、语料及外发策略在 Batch 02 前确认，稀疏词表和重排阈值随 Batch 04 评测冻结。
4. 明确测试数据和进程所有权、可删除范围、恢复方法及回归基线。Batch 01 不需要 MySQL/Redis 写入或真实模型调用。其后跨服务写入测试须经批准使用隔离库和独立 Qdrant 测试卷。

Batch 02 已结项。后续真实商家资料出站和付费调用仍须按范围授权。

## Batch 02 知识入库审批草案

文档归属、不可变原文件、状态机和尝试号已获批准。未单独冻结的容量值为离线验证起点。Embedding 参数已通过真实验收并冻结。

| 决策项 | 建议 |
|---|---|
| 文档归属 | 每个商家先使用一个逻辑知识库。Java 从认证上下文取得 `merchant_id`，用其规范十进制字符串作为该商家的 `knowledge_base_id`。上传人用于审计，同商家授权用户共享可读。跨租户文档统一返回 404。清单、详情与重新索引均依赖 Java 归属校验。 |
| 文档版本 | 现有 `knowledge_document` 行绑定不可变原文件。Batch 02 的 Qdrant `document_version` 固定为 1，原文件替换留待后续独立设计。失败后的重索引只递增 `index_attempt`，不替换文件或更新摘要。沿用 V001–V003。 |
| 原文件和输入契约 | Java 生成受控 `storage_key`，保存文件字节数、SHA-256 和上传者，原文件卷对 Python 只读。J02 仅接收当前文档 ID、尝试与截止时间，通过 P01 INDEX 获取可信文件和配置。Python 拒绝越界路径或重定向、文件摘要或大小不符、无权限请求。首版处理 UTF-8 Markdown 和可提取文本的 PDF。建议限额为文件 10 MiB、PDF 100 页、提取文本 100 万 Unicode 字符、每文档最多 128 片段，超限明确失败，不截断后标记完成。 |
| 索引状态 | V17 保存原文件及 `PROCESSING(1)` 后再调用 J02。Java 通过商家、文档、尝试号及原状态条件更新完成时间和 `READY` 或 `FAILED`。READY 需核对配置、维度、片段数、实际可见的 Point ID 和受限检索。失败保留原文件与脱敏错误。同步索引建议沿用内部 120 秒、外层 150 秒的设计预算。 |
| 重索引与故障 | V20 只接收与当前记录相符的 `expected_index_attempt`，仅在 `FAILED` 且旧写入已确认停止时递增尝试号。新授权须显式限定待清理的旧商家、文档、尝试和配置范围。Python 先清理并确认旧数据不可见，再写入新尝试。旧写入终止不明时返回冲突，清理未确认时本次尝试不能进入 READY。延迟回包、重复请求与超时均不能推进其他尝试。Java 不持有事务等待 Python、Embedding 或 Qdrant。 |
| Embedding | 千问按量付费 OpenAI 兼容端点 `https://maas.qianwenaiapi.com/compatible-mode/v1/embeddings`，模型 `text-embedding-v4`，`dimensions=1024`，`encoding_format=float`。Qdrant 命名稠密向量 `dense` 使用 Cosine，项目每批最多 8 个片段。单次请求预算为 10 秒与剩余索引预算的较小值。建议目标 800 个 Unicode 码点、重叠 100 个码点。真实文档向量写入、查询向量检索与回查已验证。 [当前平台官方接口](https://platform.qianwenai.com/docs/api-reference/text-embedding/openai-embedding) |
| 配置与出站 | 使用独立 Embedding 凭据和已核验的现有平台 HTTPS 地址。Java 受控配置明确绑定提供方、模型、维度、切分版本、`index_config_id` 与专用 Collection，初版建议标识 `knowledge-dense-v1`、Collection `shoppilot_knowledge_dense_v1`。配置或维度不匹配按 `INDEX_CONFIG_UNAVAILABLE` 失败。请求只送经批准的片段正文，正文不记日志。真实外发和额度须审批。离线验收使用固定替身，稀疏检索与 P05 留在各自批次。 |

实施顺序与验收：

1. **Java 归属和状态。** 在授权后实现 V17–V20 的当前入库范围及 INDEX Grant，冻结 J02/P01 合同与错误透传。验收两租户隔离、同商家共享、失败后查得原记录、条件更新及并发重试防重。
2. **Python 文件处理和离线 Embedding。** 实现只读共享卷校验、PDF/Markdown 有界提取、确定性切分及可替换 Embedding 适配。验收路径逃逸、摘要变化、扫描件、编码和体积边界，以及 Embedding 顺序、数量、有限浮点、维度、超时和取消。
3. **Qdrant 写入与 READY 门禁。** 复用 Batch 01 作用域写入、回查和清理。建立明确的正文写入与受限回读边界，保留检索投影最小化。用合成向量验证部分写入、错维、丢失片段、迟到成功、终止不明、按尝试删除及重新索引。只有与预期 UUID 和精确片段数一致的当前尝试可提交 READY。
4. **隔离验收。** 经批准使用专用 MySQL 和独立 Qdrant 测试卷，执行两租户上传、可见性、失败回收与重索引闭环。真实 Embedding 冒烟已通过，测试范围为合成文本及独立临时 Collection。
