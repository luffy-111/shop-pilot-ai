# Phase 10 RAG 开发计划

状态为设计待实施审批。Qdrant 产品选型已批准，现行设计见 [ADR-01](adr/ADR-01-qdrant-vector-database.md)和[架构第 7 节](ARCHITECTURE.md#7-rag-执行流程)。经营查询继续使用 Phase 09 授权、P02 权威回执与 Finish 提交机制。Phase 10 各批次按新增知识能力验收。

## 仓库盘点与改动边界

| 分类 | 盘点结果 | 后续处置 |
|---|---|---|
| 现行规范和长期上下文 | `AGENTS.md`、`README.md`、`docs/REQUIREMENTS.md`、`docs/ARCHITECTURE.md`、`docs/API.md`、`docs/DATABASE.md` | 本轮同步 Qdrant 设计、技术边界、SDK 建议及兼容说明 |
| 历史记录 | `agent-python/README.md`、`docs/V15-B_CONTRACT.md` 以及设计文档的历史版本记录 | 保留测试环境、旧选型及历史证据 |
| 已存在的公共错误契约 | Python `app/transport/sse_encoder.py` 的 `MILVUS_UNAVAILABLE` 白名单，Java `ErrorCode.java` 对应 503 与 `EventValidatorTests.java`、`InfrastructureMvcTests.java` | 新 Qdrant 适配器将不可用映射到现有兼容错误码，日志仅写脱敏的 Qdrant 故障类别。无需改旧枚举、公开 SSE 或冻结测试 |
| 物理元数据 | `V001__initial_schema.sql` 中的 `knowledge_document.milvus_collection` 及 READY CHECK，已有 `ChatMessageMapper` 查询文档显示名 | 保留迁移及现有查询。在将来的知识模块使用中立 collection 属性，显式映射旧列和已有 J02/P01 INDEX 草案的旧键。只有由 Qdrant 实际配置重建并核验的索引才可用于 RAG |
| SDK 与配置 | `agent-python/pyproject.toml`、`uv.lock`、Java POM、受版本控制的环境示例与仓库部署文件中无 PyMilvus/Qdrant 依赖或向量容器配置。代码中无 Milvus 连接器。`MILVUS_URI` 仅见旧设计 | 未来在 Python 依赖与锁文件新增获批的 Qdrant SDK，新增无密钥的向量部署和连接配置示例，接入 Python 异步适配器及生命周期。Java 无需向量 SDK |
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
| 03 有证据检索 | 实现 P05、稠密检索、Python 来源回查和独立知识工具的有界输出。对接已审批的内部来源证据与最终发布门禁 | 异租户、伪造标识、过期或非 READY 文档、旧尝试、校验不可用皆无法进入模型或公开引用。保留原经营路径及既有授权负例 |
| 04 混合检索与重排 | 加入命名稀疏向量、带过滤的 RRF 和已验证候选重排，冻结中英语料、阈值和资源预算。需要补齐旧文档稀疏向量时，使用新配置版本重新索引后再切换 | 比较 dense、sparse、hybrid 的 Recall@K、MRR、引用正确率和 P95。评估跨租户主题扰动、恶意文档、同分稳定性和空结果。外部重排另经审查，未通过时维持已验收的本地排序 |
| 05 隔离端到端验收 | Java 上传/索引/授权、Python 检索、Qdrant、P05、可信来源与 SSE 交付，含停机恢复演练 | 专用环境合成数据通过端到端引用和权限测试。可靠重启、失败收敛、索引重建与资源清理可核验。回归原 V15、P02、V003 和 Finish。真实模型调用另行授权 |

## Batch 01 准入条件

1. 负责人批准 Batch 01 范围、`qdrant/qdrant:v1.20.2` 与 `qdrant-client==1.20.0` 候选、连通方式、独立卷与测试资源预算。确认 VM 平台、可用磁盘、内存余量及所属 Docker 命名空间，保留已有 Milvus 和其他项目资源。
2. 批准最小 P05 扩展：保留原请求、候选标识、授权和拒绝语义。建议仅在允许项返回由 Java 读取的 `index_attempt` 及由有效 collection 和索引配置解析的 `index_revision`。Python 以两项可信值回查，不从提交候选或 Qdrant 自行取得权威值。此项可以先批准设计，随 Batch 03 实现。若无法提供权威当前尝试和配置证据，RAG 不对模型或前端开放。
3. 确认商家 ID 编码、确定性点 ID 规范、Payload 字段与强制过滤验收用例。Batch 01 可用合成维度并明确测试 collection 与正式 collection 隔离。真实 Embedding 模型、维度、语料及外发策略在 Batch 02 前确认，稀疏词表和重排阈值随 Batch 04 评测冻结。
4. 明确测试数据和进程所有权、可删除范围、恢复方法及回归基线。Batch 01 不需要 MySQL/Redis 写入或真实模型调用。其后跨服务写入测试须经批准使用隔离库和独立 Qdrant 测试卷。

本轮仅完成 ADR 与架构同步。负责人批准后才进入 Batch 01。
