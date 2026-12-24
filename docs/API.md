# ShopPilot AI API 接口设计

**版本：v0.14（V15-A 执行持久化与授权基础，其他协议草案保留）**

**日期：2026-11-09**

**基线：REQUIREMENTS.md v1.0.6、ARCHITECTURE.md v0.7、DATABASE.md v0.9；V001 保留 122 列，V002 目标 123 列，已应用专用测试库、未应用业务库，其他既有业务规则不变。**

**状态：V01～V14 保持原契约且已提交推送；本轮实现 V15-A 的 Java 内部事务、Grant 和恢复基础，不新增任何 HTTP 路由。V15/V16、Python、模型和 SSE 均未实现。实际测试及迁移阻塞见 backend-java/README.md，不能将设计接口当成已部署接口。**

**Phase 10 注记（2026-11-30）**：上面的版本与状态为 V15-A 历史记录。RAG 的向量后端依据 [ADR-01](adr/ADR-01-qdrant-vector-database.md) 改用 Qdrant。J02/P01 保留 `milvus_collection` 键，`MILVUS_UNAVAILABLE` 是既有 503 兼容码。Batch 03 实现默认关闭的 P05 及索引证据扩展，原四项 CHAT 动作和公开 V15 接口在默认配置下保持原状。

**Phase 11 注记（2026-12-03）**：[第 19 节](#19-phase-11-主动澄清与销售统计许可)登记 Batch 04-C 第一实施批新增的 V2 接口和内部派发许可，两端默认关闭。

**当前实现状态（2026-12-06）**：V01～V21、J01/J02、P01～P05、公开 V15/V16 SSE 与知识库文档管理均已实现。Integration 01 `PASS`、Integration 02 `PARTIAL`、Integration 03 Stage B `PASS`；Integration 02 的 A 场景浏览器证据仍缺失。Phase 11 Stage 3 真实 Qwen 语义验收仍 `OPEN`，统一路由与历史继承默认关闭；Phase 10 生产启用仍 `NOT_READY`。本文后续章节中的“未实现/待确认”属于历史版本记录，当前状态以本节和 [V1 全栈联验汇总](V1_INTEGRATION_REPORT.md) 为准。

## 1. 范围、基线与决策状态

前端统一访问 Java。Java 独占业务 MySQL、Redis、身份认证、会话持久化和文档元数据。Python 负责 Agent、模型、Embedding 与 Qdrant，通过受控 Java 工具取得经营数据。Phase 10 本轮只同步检索设计。

Java 当前正式技术基线为 JDK 17 + Spring Boot 4.1.2 + Maven + MyBatis + MySQL 8.x + Redis，依赖兼容要求见 ARCHITECTURE.md 第 12.1 节。MyBatis Starter 具体版本待锁定；框架版本同步不改变本文 28 个接口、授权及 SSE 协议。后续 JSON 实现须适配 Boot 4 的序列化机制，保留既有字符串/null/时间约定。

本次 v0.14 仅实现 V15-A Java 基础设施，仍为 28 个设计接口，不增加路径、错误码或依赖。新增 V002 文件仅增加 execution_source，V001、V12～V14 原方法保持；POM 只调整集成测试包含/排除规则。V14 已经负责人完成 ApiFox 验收并以 49a67da 提交推送。专用测试库 shop_pilot_auth_test 已获单独授权应用 V002，当前为 10 表/123 字段、agent_execution 23 列；实际业务库 shop_pilot 尚未迁移，须等 V15-A～V15-F 全部开发及整体验收完成后另行批准。应用和测试均不自动迁移。

v0.8 完成 V09 的销售统计、时区转换绝对日期范围、daily 补零和 5 秒超时；v0.9 实现 V10 并提取私有事务执行方法，本轮直接复用，原 V09/V10 SQL、时间解析及响应契约保持。

v0.7 落实了 V07～V08 分页、订单号、时间区间、历史快照、退款事实、无符号明细整数映射与一致性读取规则；该阶段没有确认统计政策，V09 由本次单独授权。

v0.6 同步了 UTC 存储/连接、API 时间点 UTC Z、Asia/Shanghai 展示，外部金额精度/内部 HALF_UP，以及 BCrypt strength=12/72 UTF-8 字节。v0.1～v0.6 的范围、测试及当时的 Milvus 决策均保留为历史记录。

### 1.1 阅读中发现的差异与处理

| 差异 | 本轮处理 |
|---|---|
| 任务模板使用 request_id，架构响应使用 requestId | JSON 顶层及 SSE 追踪字段沿用 requestId；数据库列仍为 request_id，属于序列化映射 |
| 架构路径尚无版本前缀且明确为接口草案 | 建议公开接口 /api/v1、内部接口 /internal/v1；仅细化路径，职责不变，待审核 |
| 数据库文档保留默认窗口、统计口径等待确认项 | V09～V11 已逐批确认；v0.10 已修正数据库/架构中直接冲突的历史待确认描述，本轮 V13 不修改这些文档 |
| 数据库早期结束语要求暂不创建统计接口、停止等待 | v0.10 不以历史阶段结束语阻断当时已授权 V11；后续 V12/V13 以各自授权和对应章节为准，不包括退款写入 |
| README 的健康检查说明冗余 | v0.1 曾按开发者授权删除，v0.2 复核未修改 README；本次 v0.3 仅同步现有工程与 Milvus 基础设施说明，不据此推断 Agent/RAG 已实现 |

### 1.2 已确认规则与本文建议

已确认并必须遵守：全额支付；所有退款均须关联已有支付事实的订单及满足申请/成功时间、金额约束；零金额支付订单计入支付订单数；人民币 CNY、DECIMAL(12,2)；既定服务边界、只读 Agent 工具、商家隔离与每条 Qdrant 检索分支强制商家过滤。登录相关规则包括全平台 username 唯一、username/password 登录、不区分大小写、停用占名、安全密码哈希、数据库身份来源及统一账号认证拒绝提示；已冻结的 4～32 ASCII 格式与 Locale.ROOT 小写规范化见第 3.1 节和 V01。

本版保留已确认 UTC/Asia/Shanghai、金额 BigDecimal/HALF_UP 与外部精度、BCrypt strength=12/72 字节，见第 3 节及 V01；V01～V13 既有契约不变。V14 已确认游标方案、双归属、同快照读取、预算/异常及 SourceView 结构，详见对应章节；其他接口、其余整数映射、保留周期和部署参数保留原审核状态。示例不是实际运行结果；用户名不得 trim 或修正非法输入，原始输入校验通过后才转为小写，不能将 V12 的标题 strip 规则套用到用户名。

### 1.3 刻意不增加的接口

- **自助注册、系统管理员管理接口**：PRD 未要求自助注册，首版优先商家管理员。账号及商家使用后续经授权的初始化方式准备；不开放前端自选 merchant_id、role 或管理员身份。系统管理单独规划。
- **商品/订单/支付/退款写入接口**：当前 Agent 工具只读，本轮不扩大为交易系统；业务数据由后续获准的测试数据准备流程提供。既有支付退款写入规则仍对未来所有入口有效。
- **会话删除/归档、文档删除**：PRD 没有首版删除需求；现有表无归档/删除状态。删除还涉及消息、执行、文件和向量的一致性与保留周期，本版不草率设计硬删除。
- **重复的状态接口**：订单详情包含状态，文档详情包含索引状态；无需另建同义入口。
- **Python 执行查询、独立取消接口**：执行事实由 Java 查询；关闭流触发尽力取消，不支持可靠后台任务、暂停续跑、断点重放。没有新增队列或任务服务。
- **单独启动任务再订阅 SSE**：首版使用一个 POST 流式入口，减少任务与连接的协调。健康检查属于部署运维范围，不计入本文业务接口数量。

## 2. 系统 API 总览

共 **28 个接口：Vue → Java 21 个、Java → Python 2 个、Python → Java 5 个**。方法和路径共同标识接口；表中编号与后文一一对应。

| 编号 | 方法 | 路径 | 用途 |
|---|---|---|---|
| V01 | POST | /api/v1/auth/login | 登录 |
| V02 | POST | /api/v1/auth/logout | 退出 |
| V03 | GET | /api/v1/users/me | 当前用户 |
| V04 | GET | /api/v1/merchants/me | 当前商家 |
| V05 | GET | /api/v1/products | 商品列表与筛选 |
| V06 | GET | /api/v1/products/{product_id} | 商品详情 |
| V07 | GET | /api/v1/orders | 订单列表与筛选 |
| V08 | GET | /api/v1/orders/{order_id} | 订单、明细与退款事实 |
| V09 | GET | /api/v1/analytics/sales-summary | 销售额、支付订单数及趋势 |
| V10 | GET | /api/v1/analytics/top-products | 商品销量排行 |
| V11 | GET | /api/v1/analytics/refund-summary | 退款统计 |
| V12 | POST | /api/v1/conversations | 创建会话 |
| V13 | GET | /api/v1/conversations | 当前用户会话列表 |
| V14 | GET | /api/v1/conversations/{conversation_id}/messages | 历史消息 |
| V15 | POST | /api/v1/chat/stream | 提问、创建执行并返回 SSE |
| V16 | GET | /api/v1/agent-executions/{execution_id} | 执行状态及恢复定位 |
| V17 | POST | /api/v1/knowledge/documents | 上传并同步索引 |
| V18 | GET | /api/v1/knowledge/documents | 商家文档列表 |
| V19 | GET | /api/v1/knowledge/documents/{document_id} | 文档及索引状态 |
| V20 | POST | /api/v1/knowledge/documents/{document_id}/reindex | 失败文档人工重试 |
| V21 | GET | /api/v1/knowledge/documents/{document_id}/file | 鉴权下载原文件 |
| J01 | POST | /internal/v1/agent/stream | Java 调用 Python Agent 流 |
| J02 | POST | /internal/v1/knowledge/index | Java 调用 Python 文档索引 |
| P01 | POST | /internal/v1/agent/context | Python 验证授权并读取可信上下文 |
| P02 | POST | /internal/v1/tools/sales-summary | get_sales_summary |
| P03 | POST | /internal/v1/tools/top-products | get_top_products |
| P04 | POST | /internal/v1/tools/refund-summary | get_refund_summary |
| P05 | POST | /internal/v1/knowledge/validate-candidates | 校验 RAG 候选文档 |

架构中的 /api/auth/*、/api/conversations、/api/chat/stream、/api/knowledge/documents 分别加 /v1 成为本文公开路径；/internal/agent/*、/internal/tools/*、/internal/knowledge/* 同样加 /v1。不存在需要兼容的已发布业务 API，本版不同时维护两套别名。

```mermaid
flowchart LR
    V[Vue 3] -->|公开 JSON / 上传 / POST SSE| J[Java Spring Boot]
    J -->|内部 HTTP + 服务凭据 + 执行授权| P[Python FastAPI / LangGraph]
    P -->|上下文 / 只读工具 / 来源校验| J
    J --> M[(MySQL)]
    J --> R[(Redis)]
    J -->|写原文件| F[(共享原文件卷)]
    P -->|只读原文件| F
    P -->|每条查询分支强制商家过滤| Q[(Qdrant)]
    P --> L[LLM / Embedding]
```

## 3. 通用请求规范

### 3.1 命名、Header 与类型

- URL 资源使用复数、小写和连字符；JSON 业务字段沿用数据库语义使用 snake_case，唯一既有例外是追踪字段 requestId。不要把整个数据库实体直接序列化。
- JSON 请求使用 Content-Type: application/json；响应为 application/json，字符编码 UTF-8。GET 不含 Body，不使用 GET Body 传查询条件。未知 Body 字段拒绝，防止伪造身份或静默忽略拼写错误。
- 下文接口继承本节通用 Header、权限、错误码和超时规则；不存在的 Path/Query/Body 记为无。HTTP 示例展示请求行，Header 按下表补齐，避免每处重复凭据占位符。

| Header | 公开接口 | 内部接口 |
|---|---|---|
| Authorization: Bearer <login-token> | V01 除外；V02 规则见该接口 | 不转发用户登录令牌 |
| Content-Type | JSON；V17 为带 boundary 的 multipart/form-data | application/json |
| Accept | application/json；V15 为 text/event-stream；V21 为文件类型 | J01 为 text/event-stream，其余 application/json |
| X-Service-Key | 禁止使用 | 接收服务核对对应方向的服务凭据 |
| X-Execution-Grant | 禁止使用 | J01/J02 及全部 P 接口必需，随机不透明授权 |
| X-Request-ID | 前端不必传；Java 生成并在响应返回 | 从 Java 原始调用透传，同执行应与授权上下文一致 |

外部调用者传 merchant_id、user_id、role、storage_key、SQL、内部授权字段等不受支持参数，返回 400 PARAM_INVALID。前端不通过查询参数切换租户；Java 从登录态获取商家。路径含其他商家或其他用户的私有资源，统一返回 404 RESOURCE_NOT_FOUND，避免暴露其存在。

#### Request ID 生成、校验与透传

- 默认由 Java 为每个外部 API 请求生成随机 UUID；Header 统一为请求/响应 `X-Request-ID`，JSON 字段仍是 `requestId`。响应 Header、信封和本次日志使用同一值。
- 外部 Header 可不传；如传入，必须为单个、恰好 36 字符的标准 UUID（8-4-4-4-12 十六进制格式）。空白、空值、重复 Header、逗号拼接、非标准短 UUID 或超长值均返回 HTTP 400、code=PARAM_INVALID；错误响应使用新生成的 Java UUID，不回显非法原值。
- 外部值即使格式合法也不覆盖 Java 生成的 ID，避免将可伪造或重复的外部标识当成执行主追踪 ID。Request ID 不证明身份、商家或权限，也不能替代登录令牌、服务凭据、执行授权或 client_request_id。
- Java → Python 使用当前已确定的 requestId 设置 `X-Request-ID`，Python 调 Java 内部接口时传回原值。内部原 ID 只有在服务身份、执行授权及 requestId 绑定均已验证后才采用；不能仅凭 /internal 路径或任意服务 Header 自动信任。
- 第一批基础代码只提供内部已验证 ID 的采用入口，不实现内部认证、Redis 授权或 Python 客户端。异步任务须显式携带本次 ID，不能假定日志 MDC 自动跨线程传播；完成后清理线程日志上下文。
- 这些规则用于 /api/v1 和 /internal/v1。Actuator 不进行统一信封包装；SSE/文件已提交后不再写入 JSON 错误，仍按原流式/下载协议收尾。

#### 用户名完整校验与规范化（已冻结）

原始 username 必须为 4～32 个 ASCII 字符，仅允许英文字母、数字、点号、下划线和连字符，以字母或数字开头和结尾，特殊符号不能连续。完整匹配正则 `^[A-Za-z0-9]+(?:[._-][A-Za-z0-9]+)*$`，并独立校验长度；`*` 表示该分组可重复，不是可输入字符。必须校验整个字符串，包括拒绝末尾换行，不能仅检查匹配前缀。

创建/注册、受控初始化及导入、登录共用同一顺序：先校验原始输入，非法时使用现有 HTTP 400 PARAM_INVALID，字段为 username，不查询账号；通过后由 Java 使用 `toLowerCase(Locale.ROOT)` 得到规范值，用于写入、唯一性检查或登录查询。禁止在校验前 trim/strip、删除首尾空格、截断、Unicode 归一化或其他“修正”；前端也不能自动去除空格来使非法输入通过。中文、空格、换行及其他非 ASCII 字符均拒绝。

用户名全平台唯一且停用账号占名。创建时按规范值检查全部账号，并由 `uk_user_username` 作为并发冲突的最终保障；冲突必须拒绝创建。数据库列为 VARCHAR(32) CHARACTER SET ascii COLLATE ascii_general_ci，数据库大小写不敏感，应用仍必须存储小写。首版不新增公开注册/账号写入接口，重复用户名的公开写入响应状态和 code 留待该接口获准设计时确认，不擅自新增错误码。密码不应用用户名的规范化。

### 3.2 ID、计数、金额

**待确认映射方案的接口表达**：沿用 DATABASE v0.8 中未变更的类型映射草案，数据库有符号 BIGINT 对应 Java Long，ID 及 BIGINT 序号在 JSON 中为十进制字符串；请求校验为正数、无前导零、不超过 9223372036854775807。Python 不利用任意精度整数放宽此范围，Vue 不转为 Number。UUID requestId、client_request_id、chunk_id 是标识字符串，不能套用数值 ID 校验。

V08 的 INT UNSIGNED 字段 quantity、line_no 已确认使用 Java Long，JSON 为整数 Number，支持最大 4294967295，小于 JS 安全整数上限，不能改用 Integer 或字符串。index_attempt、chunk_count、embedding_dimension 等其他 INT UNSIGNED 字段仍保留 Long/JSON Number 的映射建议，待相应接口确认。各字段遵守数据库正数/可空规则。聚合计数、total、销量及 Token/耗时等 BIGINT 语义值统一用十进制字符串或 null，避免聚合后溢出 JS 安全范围；page/page_size/top_n 等有界控制参数为 Number。

**已确认金额规则**：所有金额均为人民币元 CNY，数据库 DECIMAL(12,2)，接口以固定两位小数的字符串输出，例如 "0.00"、"150.00"。单条金额上限 9999999999.99；聚合和可超过单条上限，由 Java 精确累加并用字符串返回，不按单行字段上限截断。禁止 FLOAT/DOUBLE 或 JS 浮点数参与金额计算。统计响应 currency: "CNY" 是固定展示元数据，不是新增数据库列或多币种能力。

**已确认输入/舍入规则**：Java 使用 BigDecimal，由十进制文本解析，不经 double/float 或 JS Number 中转。外部金额最多两位小数（包括尾零的原始小数位），超过两位返回现有 400 PARAM_INVALID，不能先 HALF_UP 修正后入库。内部需要舍入时使用 RoundingMode.HALF_UP，最终金额两位；每项计算明确记录输入来源、运算、舍入边界与输出精度，避免无依据的中间重复舍入。最终快照定标及聚合返回是相应边界，保留原快照，不新增订单总额/明细金额相等约束；未来优惠/分摊等计算须另行确认公式和边界。本轮无金额写入接口，不新增接口或数据库字段。

### 3.3 时间与统计查询参数

**已确认**：API 所有时间点（普通 JSON、内部请求/结果、SSE timestamp、deadline_at 等）统一输出 ISO 8601 毫秒精度 UTC Z，如 2026-10-30T02:00:00.000Z。外部请求继续允许明确带偏移的 ISO 时间，Java 解析为 Instant 后归一为 UTC；不接受无时区时间，不把本地值直接附加 Z。Java→Python、Python→Java 及 resolved_context 使用 UTC Z。time_zone="Asia/Shanghai" 是业务日历/展示标签，business_date 是该时区的日期，不是另一种时间点输出格式。

所有 MySQL DATETIME(3) 约定保存 UTC，本身无时区；服务端与所有连接会话显式为 UTC（+00:00），CURRENT_TIMESTAMP(3) 默认/自动更新时间须在 UTC 会话下执行。Java 使用 Instant，持久化层明确 UTC 转换；Python 使用带时区的 UTC datetime；前端将 UTC 时间点按 Asia/Shanghai 展示。不依赖操作系统默认时区，不能仅修改序列化格式来声称数据库已转 UTC。本轮只记录规范，不改配置、SQL 或代码。

统计统一参数 **S**，V09～V11 为 Query，P02～P04 为 JSON：

| 字段 | 类型/必需 | 规则 |
|---|---|---|
| start_time | 时间字符串/按接口 | 区间起点；V09～V11 可与 end_time 同时省略，内部工具保持原审核契约 |
| end_time | 时间字符串/按接口 | 严格大于 start_time；V09～V11 可与 start_time 同时省略，内部工具保持原审核契约 |
| time_zone | IANA 时区名/是 | 固定 Asia/Shanghai；只说明业务日历/展示语义，start_time/end_time 在内部及响应中仍为 UTC Z；不能据此改变统计政策 |
| top_n | Number/仅排行可选 | V10 已确认默认 10、范围 1～50；不新增 limit/page_size 别名，内部接口保持原审核状态 |

**V09 已确认（2026-11-08）**：time_zone 必填且严格为 Asia/Shanghai，不接受 +08:00、UTC 或空值替代。start_time/end_time 同时省略时，Java 仅从现有 Clock 读取一次锚点，取得上海日期 D，默认区间为 [D-7 天零点, D 零点)，不含今天；两个当地零点分别转成 UTC Instant。两项同时提供时保留指定完整区间，只提供一项为 400 PARAM_INVALID。输入须明确带偏移或 Z，小数秒最多三位，多余尾零也拒绝，不 trim 或截断。按 UTC 端点计算的时长须大于零且不超过 366×24 小时；区间为 [start_time, end_time)。

**V09 已补充确认的技术范围**：start_time 不早于 1970-01-01T00:00:01.000Z，end_time 不晚于 3001-01-19T00:00:00.000Z（右端排除），超出为 400 PARAM_INVALID。这是防止 MySQL CONVERT_TZ 对不支持的日期原样返回而分错业务日，不改变 DATETIME 字段类型或存量数据。使用命名时区，而非固定加八小时，保留 Asia/Shanghai 历史时区语义。

**V10 已确认继承（2026-11-08）**：直接复用 StatisticsQuery 的默认七个完整上海自然日、不含今天、单次 Clock 锚点、偏移/毫秒校验、左闭右开、366×24 小时及上述绝对日期范围。time_zone 必填且严格为 Asia/Shanghai；不修改或复制 V09 时间解析器。V10 不按日分组，SQL 仅比较解析后的 UTC Instant，不使用系统默认时区或在 WHERE 中给 paid_at 套函数。

**V11 已确认继承（2026-11-08）**：直接复用原 StatisticsQuery 和 Clock Bean，完整继承 V09/V10 的默认七天、必填 Shanghai 时区、成对显式偏移时间、最多毫秒、左闭右开、366×24 小时及绝对日期范围。不修改解析器；只比较 succeeded_at 与 UTC Instant，无按日分组或 SQL 时区转换。

内部工具及其他接口的区间、默认值与容量按各自审核状态保留，不能因公开统计实施自动扩大适用范围。前端/Agent 必须展示解析后的实际区间；追问仅继承本会话已明确的区间，未确认的相对表达不由模型猜测。

统计口径由 Java 固定，不能由模型或客户端选择不同公式。V09 的 PAID_AT_GROSS、V10 的 PAID_AT_GROSS_QUANTITY 已获批准，正常查询不因历史候选标记返回 409。其他尚未批准的协议细节仍沿用 STATISTICS_POLICY_UNCONFIRMED 的设计；其他接口的成功样本及图示继续按各自审核状态解释。失败不能返回零冒充无数据。

### 3.4 分页、排序和建议容量

普通列表分页 **L**：page 从 1 开始，page_size 建议默认 20、最大 100，最大 page 建议 10000；超限 400，不静默截断。返回 items、page、page_size、total（十进制字符串）。分页排序由服务固定，不接受任意数据库列名；相同时间以 id 排序保持确定性。除下述 V05、V07、V13 已确认事项外，其他普通列表的默认/上限仍待确认。V14 已单独确认为消息游标分页，不适用 L，不改变 V13。

**V05 已确认（2026-11-08）**：page 默认 1、范围 1～10000；page_size 默认 20、范围 1～100。keyword 最长 128 个 Unicode 码点，省略或空字符串不筛选，其余按原值进行名称包含查询，不 trim；百分号、下划线及转义符均按字面匹配。sku 省略不筛选，提供时须为 1～64 个 ASCII 字符，按数据库 ascii_bin 区分大小写精确匹配；status 提供时只能为 ON_SALE/OFF_SHELF。非法输入或超限均为 400 PARAM_INVALID，不截断。本次仅确认 V05，不自动冻结其余列表或其他接口的建议容量。

**V07 已确认（2026-11-08）**：page 默认 1、范围 1～10000；page_size 默认 20、范围 1～100。order_no 省略不筛选，提供时为 1～64 个 ASCII 字符，不 trim，空字符串非法，区分大小写并按原值精确匹配（包括尾空格）；status 与下单时间筛选见 V07。只允许固定排序 created_at DESC、id DESC，不接受 sort 参数。

**V13 已确认（2026-11-09）**：page 默认 1、范围 1～10000；page_size 默认 20、范围 1～100。沿用现有列表 Integer.parseInt 行为，接受前导零、正号等既有形式，不额外套用 ID 词法规则；显式空串、空白、非法整数、整数溢出及超限均为 400 PARAM_INVALID，不 trim、截断或修正。合法页号超过实际末页时返回 200、items=[]、真实 total，保留请求页号。未知/重复 Query、GET Body 一律 400；不接受额外筛选或排序参数。

**V14 已确认（2026-11-09）**：只接收 page_size（默认 20，1～100）和 before_seq_no（可省略，正规范正数 Long 字符串）。page_size 沿用现有整数解析；游标不接受正号、前导零、小数或溢出，不要求对应实际消息。省略游标取得最新消息，提供时仅取 seq_no < before_seq_no；按 seq_no DESC 取 page_size+1 条，移除额外探测行后反转为 ASC。只返回 items/page_size/has_more/next_before_seq_no，不返回 page/total/offset，不执行 COUNT；不并存 OFFSET 协议。

消息最终展示按 seq_no 升序，V14 的数据库取页按上述逆序规则；会话按 updated_at、id 降序，其他列表按 created_at、id 降序。分页不承诺跨请求快照，UI 可刷新。V05 使用上述已确认的关键词规则；其他接口的商品名/关键词模糊查询最长 128 字符仍为建议。查询转义通配符并参数化，不拼接 SQL。数据库字段长度为硬边界；其他未确认的产品限制仍待确认。

建议限制：单问题 1～4000 字符；有限历史最多最近 20 条并受模型上下文预算约束；单文件 10 MiB、PDF 100 页、提取文本 100 万字符；候选文档/片段每批最多 50 条。超过文件大小返回 413；不支持类型或无可提取文本按第 11 节处理。最终阈值须实测确认，不承诺未测容量。

## 4. 通用响应与公共对象

### 4.1 JSON 信封

普通成功返回 HTTP 200（资源创建为 201）；统一结构如下。timestamp 是本响应产生时间，requestId 是 Java 生成的 UUID，内部服务透传。null 表示未知/无值，不能用 0 替代未知用量。

```json
{"code":"OK","message":"成功","data":{"id":"101"},"timestamp":"2026-11-05T02:00:00.000Z","requestId":"d6f1ea00-8444-4d4b-9ad6-117450154aa1"}
```

```json
{"code":"PARAM_INVALID","message":"end_time 必须晚于 start_time","data":{"fields":[{"field":"end_time","reason":"必须晚于 start_time"}]},"timestamp":"2026-11-05T02:00:00.000Z","requestId":"d6f1ea00-8444-4d4b-9ad6-117450154aa1"}
```

后文 **“响应 data 示例”均为该完整信封中 data 字段的 JSON**；明确列出的 HTTP 状态、公共信封和该示例共同组成响应协议，避免 28 处重复。SSE 和成功文件下载不用此信封；建立流/开始下载前的错误仍使用 JSON 信封。不得将异常堆栈、密码散列、凭据或原始模型隐藏推理放入响应。

### 4.2 公共响应对象字段

各接口示例未展开的可空字段仍按以下定义返回；字段只用于 DTO 或派生结果，不增加数据表字段。

| 对象 | 字段定义 |
|---|---|
| UserView | id、merchant_id（系统管理员可 null）、username、display_name、role、status；不含 password_hash |
| MerchantView | id、merchant_code、name、status、created_at、updated_at |
| ProductView | id、sku、name、price、status、created_at、updated_at；不含库存/类别等未设计字段 |
| OrderView | id、order_no、status、order_amount、paid_amount、ordered_at、paid_at、completed_at、cancelled_at、created_at、updated_at；后三个业务时间可按状态为 null |
| OrderItemView | id、line_no、product_id、product_name、unit_price、quantity、line_amount；名称与价格为历史快照 |
| RefundView | id、refund_no、status、amount、reason、failure_reason、requested_at、succeeded_at；原因可 null，成功时间按状态可 null |
| ConversationView | id、title（可 null）、created_at、updated_at；不返回其他用户身份和内部 next_message_seq |
| MessageView | id、execution_id、seq_no、role、content、status、sources、created_at；role 为 USER/ASSISTANT，status 为 COMPLETE/PARTIAL，用户消息 sources 为 null |
| ExecutionView | id、conversation_id、client_request_id、status、started_at、deadline_at、finished_at、duration_ms、prompt_tokens、completion_tokens、assistant_message_id、error_code、error_message；duration_ms/prompt_tokens/completion_tokens 为非负十进制字符串或 null，未知不得填 0；不含授权、内部工具原始参数或另一份最终回答 |
| DocumentView | id、original_filename、file_type、file_size（字符串）、index_status、index_attempt、chunk_count、index_started_at、index_deadline_at、index_finished_at、error_code、error_message、created_at、updated_at；不向前端返回 storage_key、collection 或内部凭据 |
| SourceView | document_id、chunk_id、original_filename、page、heading；V14 固定五字段，缺失可选位置字段输出 null；下载由 V21 按 document_id 定位，不暴露磁盘路径 |
| IntervalView | start_time、end_time、time_zone、boundary: "[start,end)"；仅在候选时间政策获批后采用该 boundary |

**V14 SourceView 结构已确认（2026-11-09）**：document_id 必填，为第 3.2 节范围内的正规范正数 ID 字符串；chunk_id、original_filename 必填非空字符串，原样保留、不 trim、不新增格式或长度限制。page 可缺省或 null，否则必须为 1～2147483647 的 JSON 整数；heading 可缺省或 null，否则必须为字符串，允许空串并原样保留。V14 输出时 page/heading 缺失均补为显式 null；来源快照仍可保存未提供位置字段的对象，不伪造页码或标题。

SQL NULL 映射 JSON null，空数组映射 []；数组中每项必须符合上述结构。使用现有 JsonMapper 严格解析完整 JSON，拒绝尾随多余 JSON，按五字段白名单投影，不透传额外内部元数据。必填缺失、类型/值错误或非法已存储 JSON 为 500 INTERNAL_ERROR，不静默丢弃、不返回原始 JSON/解析异常。V14 读取保存时已校验的历史来源，不逐次查询当前知识文档；文档后续改名或状态变化不改写历史引用，下载仍须重新校验当前身份、归属、权限和文档状态。

execution 中 assistant_message_id 是通过 chat_message.execution_id 查询得到的派生定位字段，不增加数据库列。DocumentView 的 index_finished_at 在 READY/FAILED 终态均可有值，不把“已经结束”误读为“索引成功”。

## 5. 身份认证、权限和执行授权

### 5.1 公开权限

V01 无登录要求。V02 删除当前登录态。V03 为已登录用户；其余接口要求有效商家身份 MERCHANT_ADMIN、ACTIVE 用户及 ACTIVE 商家。SYSTEM_ADMIN 不因管理身份自动取得商家分析权；本版没有切换商家或跨商家查询参数。

商品、订单和文档按当前商家共享；会话、消息、执行按 merchant_id + user_id 双重限定。查询每次都带可信租户条件，详情不能先全局按 ID 查后直接返回。用户/商家停用后拒绝继续业务访问，已有授权不得绕过当前权限。

登录使用 Java 生成的随机 Bearer 令牌，Redis 保存会话及过期时间；前端仅放内存，刷新重新登录。建议有效期 2 小时、无自动刷新接口，TTL 待确认。HTTPS/同源部署由既有部署方案落实；业务令牌不放 URL、localStorage 或日志。密码使用已确认的 Spring Security BCryptPasswordEncoder，初始 Cost Factor/strength=12，编码器自动随机盐；不自创哈希或自行管理盐。

### 5.2 内部服务认证

两个方向使用独立服务密钥：Java → Python 接收端 Python 校验一把，Python → Java 接收端 Java 校验另一把，环境配置注入、不写入仓库。内部路由不经公网代理发布，不接受浏览器调用。仅来自内网仍必须核验服务凭据；密钥轮换及内网 TLS 的具体配置待部署确认，不另引入身份平台。

服务凭据证明调用服务，**不证明其可访问某商家**。必须同时提供 X-Execution-Grant。CHAT 已确认保存 purpose、user_id、merchant_id、execution_id/conversation_id、allowed_actions、issued_at、expires_at、deadline_at、requestId、原登录 SHA-256 摘要及身份快照；每次重新验证原登录态和数据库身份，退出后下一次核验失效，其他设备不受影响。INDEX 的 document_id/index_attempt 授权保留后续设计状态，未在 V15-A 实现。

| purpose | 最小允许操作 | 不允许 |
|---|---|---|
| CHAT | context.read、sales.read、products.top.read、refunds.read、knowledge.candidates.validate | 索引文件、跨会话、交易写入 |
| INDEX | context.read、knowledge.index 当前 document_id 与 index_attempt | 经营数据工具、其他文档、聊天 |

Python 收到 J01/J02 后先校验方向服务密钥，再调用 P01。P01 返回的服务端上下文是 merchant_id/user_id 的权威来源；J01/J02 身份字段仅作一致性断言。模型的工具参数 schema 不含 merchant_id、user_id、grant、存储路径、SQL 或任意 URL。模型输出此类字段时拒绝该调用，不采纳其租户。

**每次 P01～P05 都校验**：方向凭据、grant 存在/未过期/未撤销、请求 requestId 与上下文绑定、purpose/action、运行截止时间、资源归属、当前用户与商家权限；CHAT 对应执行仍为 RUNNING，INDEX 对应文档仍为 PROCESSING 且尝试号一致。Redis/权限查询不可用返回 503 并关闭访问，不降级为信任请求参数。Python 的 Qdrant 调用同样检查剩余授权/执行时间；终态或取消后不能继续输出结果。

CHAT grant 允许本轮多次合法工具调用，到期/终态立即拒绝，不续期或复活执行。已冻结：32 字节 SecureRandom、URL-safe Base64；Redis 正向摘要键和 execution 反向键均为 210000 ms，物理 TTL 不按剩余登录时长缩短，但授权绝不能越过原登录态有效期或 started_at + 180 秒 deadline。每次核验数据库中的精确 CHAT_API、RUNNING、deadline；签发、核验及撤销使用条件 Lua，不通过 SCAN 找键。终态提交后精确撤销；Python 不把 grant 放入 Prompt、Qdrant、来源或前端事件。INDEX TTL 尚未冻结，不能自动继承 CHAT 的值。

### 5.3 超时等级和重试

| 代号 | 适用 | 建议预算（待确认） |
|---|---|---|
| T1 | 登录、列表、详情、授权、候选检查 | 服务端 5 秒；浏览器普通请求 10 秒 |
| T2 | 统计与业务工具 | 查询/工具 5 秒；内部建连 3 秒，均受整轮剩余时间限制 |
| T3 | 聊天 | 已冻结整轮 180 秒、单模型最多 60 秒、最多 6 次模型/5 次工具；调用均受剩余 deadline 限制，前端/代理等待值须后续按 180 秒加收尾余量重新确认，不沿用旧 150 秒候选 |
| T4 | 同步上传/重索引 | 索引 120 秒，外层预留上传与收尾时间；建议 150 秒等待 |
| T5 | 原文件下载 | 建议建连 3 秒、无数据空闲 30 秒、总计 150 秒；按大小实测 |

V09 的查询与独立只读事务预算已正式确认 5 秒，真实 SQL 超时为 504 TOOL_TIMEOUT；连接或普通数据服务不可用为 503 DATA_SERVICE_UNAVAILABLE。不能把所有数据库异常统一报成超时。上述 T2 的其他工具、内部建连与其他等级预算仍保留原待确认状态。

V10 已确认复用同一只读事务与 5 秒查询预算，以及 504 TOOL_TIMEOUT / 503 DATA_SERVICE_UNAVAILABLE 映射；商品关联异常使用现有 500 INTERNAL_ERROR，不新增错误码，不改变 V09 的异常语义。

**V12 已确认（2026-11-09）**：服务端总预算 5 秒，调用方等待预算 10 秒；数据库暂时故障、操作超时和提交失败统一 503 DATA_SERVICE_UNAVAILABLE，不使用统计接口的 504 TOOL_TIMEOUT。当前写事务 timeout=5、两个 Mapper/JDBC 操作均有 5 秒上限并受事务剩余时间限制，Service 使用单调时钟在操作边界及提交后拒绝超预算成功；这不能硬取消 JDBC commit、回滚或此前的认证/请求解析/连接池等待。因此整条 HTTP 链路的 5 秒硬截止尚未保证，不能把 SQL 超时验证等同于提交或请求总时限验证；不据此将已确认预算降为候选。其他 T1 接口仍保持原审核状态。

**V13 已确认（2026-11-09）**：数据库查询/独立只读事务预算 5 秒，调用方等待 10 秒。COUNT、分页查询的 Mapper/JDBC 超时均为 5 秒并受同一事务剩余时间限制，Service 在操作边界及只读事务完成后检查单调时钟预算。数据库不可用、查询/事务超时返回 503 DATA_SERVICE_UNAVAILABLE，不使用 504 TOOL_TIMEOUT。此预算不能解释为完整 HTTP 链路硬截止，不能硬取消全部连接等待、提交或回滚；认证及请求解析也不由该数据库预算完整覆盖。V12 的写入及已知硬截止限制保持。

**V14 已确认（2026-11-09）**：复用独立只读 REPEATABLE_READ、REQUIRES_NEW 和 5 秒数据库查询/事务预算，调用方等待 10 秒；归属 SELECT 和消息 SELECT 均受同一事务剩余时间限制。数据库不可用、查询/事务超时统一 503 DATA_SERVICE_UNAVAILABLE，不使用统计 504；认证 Redis 故障仍为 503 AUTH_STATE_UNAVAILABLE。预算不代表整个 HTTP 链路绝对硬截止，不能硬取消全部认证、解析、连接池等待或阻塞中的提交/回滚。

心跳建议 15 秒，仅保活，不延长硬截止时间。预算不足时不得再启动完整模型调用。内部读请求对瞬时网络失败最多额外重试一次，累计仍在原预算内；401/403/400/409 不自动重试。J01/J02、上传、重索引和落库均不盲目重发。流已经输出后不自动重跑模型。超时参数不是已确认的性能承诺。

### 5.4 Docker 部署与 Python 单 Worker 约束

沿用 ARCHITECTURE.md 第 11 节的单机 Docker Compose 部署。首版 Python 服务启动时显式设置 Uvicorn **workers=1**（启动参数 `--workers 1`），只部署一个 Python 容器副本；不得使用多 Worker、多副本、自动扩容或生产热重载造成多个执行进程。此处仅约束部署，不生成 Dockerfile/Compose 文件或运行启动命令。Uvicorn 的 Worker 配置能力参考[官方部署说明](https://www.uvicorn.org/deployment/)。

V20/J02 的索引运行标记及 J01 的执行防重标记只在该进程内有效，属于辅助保护；MySQL 中的执行/文档状态、唯一键、会话事务及 index_attempt 仍是权威业务事实。进程重启会丢失内存标记，不能据此认定原索引完成或旧任务已停；继续执行 V20 的旧任务终止确认规则。模型和文件索引等待期间不持有 MySQL 事务。

未来多 Worker 或多副本必须先重新设计跨进程任务协调、取消与旧任务终止确认，再评审重试及共享文件访问；不能直接调大 workers 或扩容副本并沿用当前保护。首版不增加 Redis 锁、消息队列或其他新组件，现有 Redis 仍用于登录态和短期执行授权。

## 6. Vue → Java 接口

本节调用方均为 Vue、接收方均为 Java。除 V01 和 V02 特例外，使用公开 Bearer Header 与第 5.1 节权限。接口按适用场景使用第 11 节的通用错误；V01 的账号认证拒绝仅返回其明确规定的 401 LOGIN_FAILED，不套用已登录请求的 ACCOUNT_DISABLED。要求特定请求媒体类型的接口还可能返回 415 REQUEST_MEDIA_TYPE_UNSUPPORTED。所有响应 data 示例适用第 4.1 节信封。

### V01 用户登录 — POST /api/v1/auth/login

用途：按已冻结的方案 A 验证用户名和密码并建立 Redis 登录态。无 Path/Query。Body 仅 username、password 两字段：username 必填字符串，原始输入必须满足第 3.1 节 4～32 ASCII 长度和完整正则校验；password 必填字符串，原始 UTF-8 编码最多 72 字节，不回显、不记录，不去空格或改变大小写。不要求 merchant_id 或商家编号，客户端也不能提交 user_id、role 等身份字段。

username 在所有商家和系统管理员间全局唯一，匹配不区分大小写，停用账号继续占名；账号准备/未来创建同样遵守。Java 先校验原始输入，合法后以 `toLowerCase(Locale.ROOT)` 规范化并查询小写用户名；例如 Demo_Admin 与 demo_admin 对应同一账号。前后空格、连续符号或非 ASCII 等非法输入直接返回 400 PARAM_INVALID，不尝试修正或查询，不进入 401 凭据拒绝分支。数据库通过 ascii_general_ci 和原全局唯一键保护大小写不敏感唯一性。

密码采用 Spring Security BCryptPasswordEncoder，初始 Cost Factor/strength=12。编码器自动生成随机盐，数据库仅存完整编码哈希，通过 PasswordEncoder.matches() 校验，不能对密码再次 encode 后比较字符串；禁止自实现哈希或管理盐。创建/受控初始化/导入及登录均先校验原始 UTF-8 字节长度，超过 72 字节统一 400 PARAM_INVALID，字段 password，不查账号、不截断或修正；@Size 的字符数不足以实现该限制。成本参数保持可配置，修改须审核，不能使用默认成本冒充 12。本轮不改依赖、不实现编码器或自动重哈希历史记录。

凭据及状态检查成功后，user_id、merchant_id、role 从数据库用户记录取得，由 Java 建立登录上下文；不从客户端指定商家或角色。MERCHANT_ADMIN 必须关联 merchant_id，SYSTEM_ADMIN 首版沿用既有 CHECK 使用 NULL。

```http
POST /api/v1/auth/login
```

```json
{"username":"demo_admin","password":"example-only-password"}
```

HTTP 200，响应 data 示例：

```json
{"access_token":"<opaque-login-token>","token_type":"Bearer","expires_in":7200,"user":{"id":"101","merchant_id":"1","username":"demo_admin","display_name":"演示商家","role":"MERCHANT_ADMIN","status":"ACTIVE"}}
```

expires_in 为实际配置的剩余秒数，7200 只是建议样本。账号不存在、密码不匹配、账号或所属商家停用导致的登录认证拒绝，均返回 HTTP 401、code=LOGIN_FAILED、message="账号或密码错误"；data 为 null，不返回“用户不存在”“已停用”或状态差异。V01 不再用 ACCOUNT_DISABLED 区分该类失败；已登录受保护请求的停用检查仍保留原 403 ACCOUNT_DISABLED。

参数错误仍为 400 PARAM_INVALID，限流仍为 429 RATE_LIMITED，认证/数据依赖故障仍按既有 503 AUTH_STATE_UNAVAILABLE / DATA_SERVICE_UNAVAILABLE 等规则处理，不能掩盖为密码错误。按账号与来源限流的阈值、TTL 待确认。T1；Redis 不可用时不签发无服务端状态的令牌。本轮只冻结协议，不实现登录或新增错误码。

### V02 用户退出 — POST /api/v1/auth/logout

用途：删除当前 Bearer 登录态，前端清空内存并中止正在持有的聊天流。无 Path/Query/Body。开发者于 2026-11-07 正式确认幂等退出：Bearer 格式合法时，重复退出、已过期或不存在的登录态均返回 200、logged_out=true；缺少/格式错误的 Bearer 返回 401 AUTH_REQUIRED。仅退出当前会话，不宣称清除该账号所有终端登录；Redis 删除失败仍按下述 503 处理，不能声称撤销成功。

```http
POST /api/v1/auth/logout
```

HTTP 200，响应 data 示例：

```json
{"logged_out":true}
```

T1；Redis 删除失败返回 503 AUTH_STATE_UNAVAILABLE，前端仍可清理本地令牌，但服务端不得声称已撤销。授权原登录态关联策略见第 5.2 节。

### V03 获取当前用户 — GET /api/v1/users/me

用途：恢复当前页面用户展示，不接收 user_id 或 merchant_id。无 Path/Query/Body。返回 UserView。

```http
GET /api/v1/users/me
```

HTTP 200，响应 data 示例：

```json
{"id":"101","merchant_id":"1","username":"demo_admin","display_name":"演示商家","role":"MERCHANT_ADMIN","status":"ACTIVE"}
```

SYSTEM_ADMIN 的 merchant_id 可 null，但不自动获得其他 V 接口权限。T1；失效 401，停用 403，不返回密码散列。

### V04 获取当前商家 — GET /api/v1/merchants/me

用途：同时满足商家信息和当前用户所属商家查询，不另设任意商家 ID 入口。无 Path/Query/Body。

```http
GET /api/v1/merchants/me
```

HTTP 200，响应 data 示例：

```json
{"id":"1","merchant_code":"DEMO001","name":"演示餐厅","status":"ACTIVE","created_at":"2026-10-01T00:00:00.000Z","updated_at":"2026-10-01T00:00:00.000Z"}
```

无商家身份 403 MERCHANT_SCOPE_REQUIRED；商家停用 403 ACCOUNT_DISABLED。T1。

### V05 商品列表 — GET /api/v1/products

Query：L 分页；keyword 可选，按名称包含查询；sku 可选，1～64 字符精确匹配；status 可选 ON_SALE/OFF_SHELF。筛选共同使用 AND。无 Body。排序 created_at、id 降序。

本接口分页、关键词与 SKU 校验采用第 3.4 节 V05 已确认规则；不接受 merchant_id、user_id、role、任意排序列或其他未列出的 Query，也不接受重复的同名参数。

```http
GET /api/v1/products?page=1&page_size=20&keyword=套餐&status=ON_SALE
```

HTTP 200，响应 data 示例：

```json
{"items":[{"id":"301","sku":"P001","name":"双人套餐","price":"30.00","status":"ON_SALE","created_at":"2026-10-01T00:00:00.000Z","updated_at":"2026-10-01T00:00:00.000Z"}],"page":1,"page_size":20,"total":"1"}
```

空列表是成功。未知状态/超限 400 PARAM_INVALID；T1。无库存/类别筛选，当前表没有相应事实。

### V06 商品详情 — GET /api/v1/products/{product_id}

Path：product_id 为第 3.2 节 ID；无 Query/Body。返回 ProductView，当前价格不能替换订单快照。

```http
GET /api/v1/products/301
```

HTTP 200，响应 data 示例：

```json
{"id":"301","sku":"P001","name":"双人套餐","price":"30.00","status":"ON_SALE","created_at":"2026-10-01T00:00:00.000Z","updated_at":"2026-10-01T00:00:00.000Z"}
```

ID 非法 400，缺失/跨商家 404 RESOURCE_NOT_FOUND；T1。

### V07 订单列表 — GET /api/v1/orders

Query：page、page_size、order_no、status、ordered_start、ordered_end。分页与订单号采用第 3.4 节 V07 已确认规则；status 提供时只允许 CREATED/PAID/COMPLETED/CANCELLED。ordered_start、ordered_end 同时省略或同时提供，提供时必须明确带时区偏移（或 Z），小数秒最多三位，超过毫秒精度（包括多余尾零）直接返回 400 PARAM_INVALID，不截断；解析为 UTC Instant 后要求起点严格早于终点，按已确认的 [ordered_start, ordered_end) 左闭右开区间仅筛 ordered_at，不筛 paid_at，也不复用统计查询的候选跨度限制。筛选条件按 AND 组合，无统计默认区间。

无 Body，不接受 merchant_id、user_id、role、sort、未知或重复 Query 参数。固定 created_at DESC、id DESC；返回 PageView<OrderView>，total 为字符串，空列表正常返回 HTTP 200、items=[]、total="0"。

```http
GET /api/v1/orders?page=1&page_size=20&status=PAID&order_no=O3
```

HTTP 200，响应 data 示例（零金额已支付订单）：

```json
{"items":[{"id":"403","order_no":"O3","status":"PAID","order_amount":"0.00","paid_amount":"0.00","ordered_at":"2026-11-02T03:55:00.000Z","paid_at":"2026-11-02T04:00:00.000Z","completed_at":null,"cancelled_at":null,"created_at":"2026-11-02T03:55:00.000Z","updated_at":"2026-11-02T04:00:00.000Z"}],"page":1,"page_size":20,"total":"1"}
```

status 是当前状态；“支付事实”用 paid_at，而不是 status=PAID 或 paid_amount>0。服务从可信 LoginPrincipal 取得 merchant_id，COUNT 与分页 SQL 均强制绑定该商家，订单归商家共享，不按当前 user_id 缩小范围。两次业务查询在同一个独立只读 REPEATABLE_READ 事务内完成，返回同一快照的 total 和 items；不承诺不同分页请求之间快照相同。正常及空列表均固定两次业务 SQL，不包含认证查询。

错误：400 PARAM_INVALID；401 AUTH_REQUIRED；停用用户/商家 403 ACCOUNT_DISABLED；SYSTEM_ADMIN 无商家查询范围时 403 MERCHANT_SCOPE_REQUIRED；MySQL 暂不可用 503 DATA_SERVICE_UNAVAILABLE；Redis 不可用 503 AUTH_STATE_UNAVAILABLE。沿用现有信封与 Request ID；T1。

### V08 订单详情及状态 — GET /api/v1/orders/{order_id}

Path：order_id，沿用第 3.2 节正数 ID 字符串校验；无 Query/Body。返回且只返回 order: OrderView、items: OrderItemView[]、refunds: RefundView[]。仅查询，不支付/取消/退款。明细按 line_no ASC；退款返回 PROCESSING、SUCCEEDED、FAILED 全部状态，按 requested_at ASC、id ASC。可见订单没有明细或退款时，对应集合为 []，不作为 404。

OrderView 字段为 id、order_no、status、order_amount、paid_amount、ordered_at、paid_at、completed_at、cancelled_at、created_at、updated_at。OrderItemView 字段为 id、line_no、product_id、product_name、unit_price、quantity、line_amount；product_name、unit_price、quantity、line_amount 直接取历史 order_item 快照，不关联 product 的当前名称/价格，不返回当前 SKU，不重新计算明细金额、订单金额或退款净额。quantity、line_no 的 Java Long/JSON Number 约定见第 3.2 节。RefundView 字段为 id、refund_no、status、amount、reason、failure_reason、requested_at、succeeded_at。原支付额和支付时间不受退款覆盖；不增加可退金额、净销售额或退款汇总字段。ID 为字符串，金额为两位 CNY 字符串，时间为毫秒 UTC Z，可空字段保留 null。

同一个独立只读 REPEATABLE_READ 事务中，先以 merchant_id + order_id 查询订单，确认可见后分别查询同商家的明细、退款。正常固定三次业务 SQL；不存在或跨商家时仅一次订单 SQL，统一 404 RESOURCE_NOT_FOUND，不继续查询子表。不关联两个集合形成笛卡尔积，不按明细逐条查询，记录增加不增加 SQL 次数。独立订单事务不复用或改变 AuthService 的写入事务配置，调用方即使已有其他隔离级别的写事务也不加入；认证 SQL 不计入上述次数。

```http
GET /api/v1/orders/401
```

HTTP 200，响应 data 示例：

```json
{"order":{"id":"401","order_no":"O1","status":"PAID","order_amount":"100.00","paid_amount":"100.00","ordered_at":"2026-10-30T01:55:00.000Z","paid_at":"2026-10-30T02:00:00.000Z","completed_at":null,"cancelled_at":null,"created_at":"2026-10-30T01:55:00.000Z","updated_at":"2026-10-30T02:00:00.000Z"},"items":[{"id":"501","line_no":1,"product_id":"301","product_name":"套餐 P1","unit_price":"30.00","quantity":2,"line_amount":"60.00"},{"id":"502","line_no":2,"product_id":"302","product_name":"套餐 P2","unit_price":"40.00","quantity":1,"line_amount":"40.00"}],"refunds":[{"id":"601","refund_no":"R1","status":"SUCCEEDED","amount":"20.00","reason":null,"failure_reason":null,"requested_at":"2026-10-30T02:05:00.000Z","succeeded_at":"2026-10-30T02:06:00.000Z"},{"id":"602","refund_no":"R2","status":"SUCCEEDED","amount":"10.00","reason":null,"failure_reason":null,"requested_at":"2026-10-31T01:00:00.000Z","succeeded_at":"2026-10-31T01:01:00.000Z"},{"id":"603","refund_no":"R3","status":"FAILED","amount":"5.00","reason":null,"failure_reason":"示例失败","requested_at":"2026-10-31T02:00:00.000Z","succeeded_at":null}]}
```

错误：400 PARAM_INVALID（非法 ID、Query 或 Body）、404 RESOURCE_NOT_FOUND；401/403/503 与 V07 相同；T1。退款集合很大时后续再评估独立分页，不先增加新接口或截断当前集合。

### V09 实付销售额与支付订单统计 — GET /api/v1/analytics/sales-summary

Query：start_time/end_time/time_zone，采用第 3.3 节 V09 已确认规则，不支持 top_n。拒绝未知/重复 Query、GET Body 及 merchant_id/user_id/role/basis 等客户端范围或口径参数。当前商家只从可信 LoginPrincipal 获取，同商家用户共享经营事实；SYSTEM_ADMIN 无商家统计权限。

返回且只返回 interval、currency、basis、sales_amount、paid_order_count、has_data、daily。currency 固定 CNY，basis 固定 PAID_AT_GROSS。interval 为 start_time/end_time/time_zone/boundary，时间点统一毫秒 UTC Z，boundary 固定 [start,end)。daily 每项为 business_date（上海 YYYY-MM-DD）、sales_amount、paid_order_count，日期升序。

只查询 orders：按 merchant_id + paid_at 区间聚合 SUM(paid_amount)、COUNT(*)。paid_at 非空代表支付事实，不按 paid_amount>0 或当前订单 status 判断；零金额支付计一单，退款、完成或支付后取消均保留原销售事实。禁止关联 order_item/refund，禁止 SUM(DISTINCT paid_amount)。使用一次按上海日期分组的 SQL，Java 从同一组结果精确求总计，避免总计/daily 使用不同数据库快照。

daily 必须补齐所有与请求区间相交的上海自然日，没有支付记录的日期返回 sales_amount="0.00"、paid_order_count="0"；部分日期只统计请求区间内事实。end 恰好为上海零点时，不包含该日期。无支付记录时总金额/单数为 "0.00"/"0"、has_data=false，仍补齐 daily；有零金额支付时 has_data=true。金额 SQL/Java 均精确计算，JSON 固定两位字符串；聚合金额不受单行 DECIMAL(12,2) 上限截断，计数为十进制字符串。

默认区间请求示例：

```http
GET /api/v1/analytics/sales-summary?time_zone=Asia%2FShanghai
```

```http
GET /api/v1/analytics/sales-summary?start_time=2026-10-28T16:00:00.000Z&end_time=2026-11-04T16:00:00.000Z&time_zone=Asia%2FShanghai
```

HTTP 200，响应 data 示例（已确认口径，包含区间全部日期）：

```json
{"interval":{"start_time":"2026-10-28T16:00:00.000Z","end_time":"2026-11-04T16:00:00.000Z","time_zone":"Asia/Shanghai","boundary":"[start,end)"},"currency":"CNY","basis":"PAID_AT_GROSS","sales_amount":"150.00","paid_order_count":"3","has_data":true,"daily":[{"business_date":"2026-10-29","sales_amount":"0.00","paid_order_count":"0"},{"business_date":"2026-10-30","sales_amount":"100.00","paid_order_count":"1"},{"business_date":"2026-10-31","sales_amount":"0.00","paid_order_count":"0"},{"business_date":"2026-11-01","sales_amount":"50.00","paid_order_count":"1"},{"business_date":"2026-11-02","sales_amount":"0.00","paid_order_count":"1"},{"business_date":"2026-11-03","sales_amount":"0.00","paid_order_count":"0"},{"business_date":"2026-11-04","sales_amount":"0.00","paid_order_count":"0"}]}
```

独立 readOnly=true、REPEATABLE_READ、REQUIRES_NEW 事务内执行一次业务 SELECT，查询和事务预算均为 5 秒；不复用或修改认证写事务。服务端 MySQL 命名时区必须可用，转换异常不得被丢弃后伪装成零数据。错误：400 PARAM_INVALID；401 AUTH_REQUIRED；403 ACCOUNT_DISABLED/MERCHANT_SCOPE_REQUIRED；503 AUTH_STATE_UNAVAILABLE/DATA_SERVICE_UNAVAILABLE；真实查询超时 504 TOOL_TIMEOUT；未知程序错误沿用 500 INTERNAL_ERROR。沿用统一信封与 Request ID，不新增错误码；V10/V11 各自契约见后续小节，不改变本接口。

### V10 商品销量排行 — GET /api/v1/analytics/top-products

Query：time_zone、start_time、end_time、top_n。时间完全继承第 3.3 节 V10 已确认规则；默认最近七个完整上海自然日不含今天，最大 366 天并继承 1970～3001 技术边界，显式范围成对且最多毫秒。top_n 省略为 10，提供时为 1～50 的整数；0、负数、小数、空串、非数字、超限均为 400 PARAM_INVALID，不修正为默认值。拒绝重复参数、未知 Query、GET Body、limit/page_size 等别名及客户端 merchant_id/user_id/role/basis/sort。V09 白名单保持不变，仍拒绝 top_n。

正式口径为 PAID_AT_GROSS_QUANTITY：以 orders.paid_at 非空确定支付事实并按区间筛选，SUM(order_item.quantity)，不按订单当前 status 或 paid_amount>0 过滤。零金额支付、完成、支付后取消均保留原件数，退款不扣减，不 JOIN refund。同商品跨订单、多明细及相同 quantity 的行全部累加，不使用 SUM(DISTINCT quantity)，不按历史 product_name 分组。

先按 merchant_id/product_id 聚合、排序并绑定 LIMIT，再 LEFT JOIN 同商家的当前 product.name。订单、明细及商品各自显式绑定可信商家，关联同时包含商家和业务 ID；商家只来自 LoginPrincipal.require(request).requireMerchantId()。商品改名后显示当前名称，下架不排除；V08 的历史名称快照保持不变。

排序固定 quantity DESC、product_id 数值 ASC；Service 按最终结果位置生成连续 rank=1…N，不扩展并列项。正常及空结果均一次业务 SELECT，不按商品逐条查询。统计出销量但当前商品不存在，或当前名称为 null/空串/空白时，整次返回 500 INTERNAL_ERROR、data=null；不丢弃、不回退历史名称、不返回部分排行，不暴露内部 SQL 或结构。

data 严格为 interval、basis、top_n、has_data、items，不返回 currency。interval 复用 StatisticsIntervalView；basis 固定 PAID_AT_GROSS_QUANTITY；top_n 和 rank 为 Number，has_data 为 Boolean；每项仅 rank/product_id/product_name/quantity。product_id 为十进制字符串，quantity 为十进制整数字符串：SUM 用 BigDecimal 接收，再 toBigIntegerExact().toString()，不转浮点或 Integer，不按 INT UNSIGNED 单行上限截断。

默认区间示例：

```http
GET /api/v1/analytics/top-products?time_zone=Asia%2FShanghai
```

```http
GET /api/v1/analytics/top-products?start_time=2026-10-31T16:00:00.000Z&end_time=2026-11-07T16:00:00.000Z&time_zone=Asia%2FShanghai&top_n=10
```

HTTP 200，响应 data 示例：

```json
{"interval":{"start_time":"2026-10-31T16:00:00.000Z","end_time":"2026-11-07T16:00:00.000Z","time_zone":"Asia/Shanghai","boundary":"[start,end)"},"basis":"PAID_AT_GROSS_QUANTITY","top_n":10,"has_data":true,"items":[{"rank":1,"product_id":"301","product_name":"商品A","quantity":"10"},{"rank":2,"product_id":"302","product_name":"商品B","quantity":"1"},{"rank":3,"product_id":"303","product_name":"商品C","quantity":"1"}]}
```

无商品销售记录时为 HTTP 200、items=[]、has_data=false，interval/basis/top_n 正常返回；不足 N 项不补位，不作为 404 或 500。有支付订单但没有符合条件的明细也为空排行。独立只读 REPEATABLE_READ、REQUIRES_NEW 事务和查询预算均为 5 秒；V09 的私有事务执行/错误映射复用，不改变其行为。

空数据的 data 示例：

```json
{"interval":{"start_time":"2026-10-31T16:00:00.000Z","end_time":"2026-11-07T16:00:00.000Z","time_zone":"Asia/Shanghai","boundary":"[start,end)"},"basis":"PAID_AT_GROSS_QUANTITY","top_n":10,"has_data":false,"items":[]}
```

错误：400 PARAM_INVALID；401 AUTH_REQUIRED；403 ACCOUNT_DISABLED/MERCHANT_SCOPE_REQUIRED；503 AUTH_STATE_UNAVAILABLE/DATA_SERVICE_UNAVAILABLE；真实查询超时 504 TOOL_TIMEOUT；商品关联异常及未知程序错误 500 INTERNAL_ERROR。沿用统一响应和 Request ID，SYSTEM_ADMIN 不获得跨商家统计权限，不新增错误码。V11 单独按后续小节契约实现，本接口保持不变。

### V11 退款统计 — GET /api/v1/analytics/refund-summary

Query 严格只允许 time_zone、start_time、end_time；time_zone 必填且为 Asia/Shanghai，两个时间同时省略或同时提供，完整继承第 3 节 StatisticsQuery 规则。拒绝未知/重复 Query、merchant_id、top_n、page、page_size 和 GET Body，返回 400 PARAM_INVALID；不修改 V09/V10 白名单。商家只从 LoginPrincipal.require(request).requireMerchantId() 取得，SYSTEM_ADMIN 不获得跨商家统计权限。

正式口径 SUCCEEDED_AT：仅统计当前商家 status='SUCCEEDED' 且 succeeded_at 落在 [start,end) 的退款；PROCESSING/FAILED 不计入。refund_amount=SUM(amount)，refund_count=COUNT(*)，refunded_order_count=COUNT(DISTINCT order_id)，在整个区间去重。同单跨日多笔仍只算一个退款订单。允许本期退款对应前期支付或已支付后取消的订单，不限制原订单 paid_at 在本期，不改写原 paid_amount/paid_at，不将不同期间销售额减退款称为订单净收入。

只查询 refund，一次业务聚合 SELECT 同时计算三项，无 JOIN、GROUP BY、SUM(DISTINCT amount) 或时间列函数；merchant_id 和时间均参数绑定。沿用 idx_refund_merchant_success，不新增索引或字段。Mapper 投影 RefundTotals 使用 BigDecimal/BigInteger/BigInteger，金额精确求和后使用原金额格式化方法，不按单行 DECIMAL(12,2) 上限截断，不使用 float/double。

data 包含且仅包含 interval、currency、basis、refund_amount、refund_count、refunded_order_count、has_data。interval 复用 StatisticsIntervalView，毫秒 UTC Z、Asia/Shanghai、[start,end)；currency 固定 CNY，basis 固定 SUCCEEDED_AT。金额固定两位十进制字符串，两项计数为十进制整数字符串；has_data 为 Boolean，正式定义为 refund_count>0。不返回 daily、分页、退款列表或 Top N。

```http
GET /api/v1/analytics/refund-summary?start_time=2026-10-28T16:00:00.000Z&end_time=2026-11-04T16:00:00.000Z&time_zone=Asia%2FShanghai
```

HTTP 200，响应 data 示例：

```json
{"interval":{"start_time":"2026-10-28T16:00:00.000Z","end_time":"2026-11-04T16:00:00.000Z","time_zone":"Asia/Shanghai","boundary":"[start,end)"},"currency":"CNY","basis":"SUCCEEDED_AT","refund_amount":"30.00","refund_count":"2","refunded_order_count":"1","has_data":true}
```

同单两笔成功退款计 2 笔、1 单，相同金额不去重。无成功退款为 HTTP 200，refund_amount="0.00"、refund_count="0"、refunded_order_count="0"、has_data=false，其他字段保留；查询失败不是零。数据库 CHECK(amount>0) 不允许零金额真实退款，不因 has_data 的存在性定义放开约束。

独立 readOnly=true、REPEATABLE_READ、REQUIRES_NEW 事务及 Mapper 查询预算均 5 秒，复用 AnalyticsService.read()。错误：400 PARAM_INVALID；401 AUTH_REQUIRED；403 ACCOUNT_DISABLED/MERCHANT_SCOPE_REQUIRED；503 AUTH_STATE_UNAVAILABLE/DATA_SERVICE_UNAVAILABLE；真实查询超时 504 TOOL_TIMEOUT；未知程序错误 500 INTERNAL_ERROR。沿用统一信封和 Request ID，已确认口径不再返回“口径未确认”的 409；不新增错误码，不实现退款写入或内部 P04。

### V12 创建会话 — POST /api/v1/conversations

请求体必须是 JSON 对象；{}、{"title":null} 或仅包含字符串 title 均合法。空 Body、JSON null、数组/字符串/数字/布尔根值、损坏 JSON、未知字段、非字符串且非 null 的 title、任意 Query 均为 400 PARAM_INVALID。仅接受 application/json；未知字段由现有 Jackson 规则拒绝，标题严格按 JSON 字符串解析，不进行数字/布尔转字符串。无 Path/Query，不调用会拒绝非空 Body 的 ReadRequest.validate()。

title 缺省或显式 null 保存 SQL NULL；其余先使用 Java String.strip()，再以 codePointCount(0,length()) 校验 1～200 个 Unicode 码点。空串、纯空白和超过 200 码点返回 400，不截断、不生成默认标题、不新增其他字符限制。数据库保存处理后的值；不把 UTF-16 String.length() 当作字符数，也不把标题规则用于登录凭据。

merchant_id、user_id 只从同一 LoginPrincipal 取得；客户端 Body/Query/Header 不能决定归属，SYSTEM_ADMIN 返回 403 MERCHANT_SCOPE_REQUIRED。INSERT 绑定可信 merchant_id/user_id/title，省略 next_message_seq/created_at/updated_at，使用现有默认值 1 及数据库 UTC 时间。MySQL BIGINT AUTO_INCREMENT 经 JDBC generated keys 回填到可写 Conversation 对象，不用 MAX(id) 或生成 UUID 代替；在同一短写事务内按 merchant_id + user_id + id 回读，再提交，提交成功后才构造 HTTP 201 成功响应。正常一次 INSERT + 一次 SELECT；无关联查询、无 N+1，复用既有 UTC TypeHandler。

只创建 conversation，不创建 chat_message、agent_execution、欢迎语或执行授权，不调用 Python/模型，没有新增会话状态字段。未命名保持 null；首问截取标题属于未来 V15，规则未在本轮实现或追加确认。

```http
POST /api/v1/conversations
```

```json
{"title":"本周经营分析"}
```

HTTP 201，响应 data 示例：

```json
{"id":"701","title":"本周经营分析","created_at":"2026-11-05T02:00:00.000Z","updated_at":"2026-11-05T02:00:00.000Z"}
```

响应 data 包含且仅包含 id、title、created_at、updated_at；id 是十进制字符串，title 为字符串或显式 null，时间为毫秒 UTC Z，使用 ApiResponse 五字段信封和原 Request ID。创建无标题会话时 title=null，不省略该字段。

V12 不提供幂等保证；两次独立有效 POST 即使同标题也分别创建不同 ID。没有 client_request_id、Redis 去重、幂等表或标题唯一约束，不能用 requestId 防重。客户端超时不自动重发；提交结果不确定时不能承诺会话未创建，不补偿删除或自动重试。可刷新已实现的 V13 列表核对，但列表不提供恰好一次保证，也不能据此自动重发 POST。

复用独立短写事务 REQUIRES_NEW、readOnly=false，提交/回读失败不返回成功。服务端/调用方 5 秒/10 秒预算及当前硬截止限制见第 5.3 节。错误：400 PARAM_INVALID；401 AUTH_REQUIRED；403 ACCOUNT_DISABLED/MERCHANT_SCOPE_REQUIRED；405 METHOD_NOT_ALLOWED；406 NOT_ACCEPTABLE；415 REQUEST_MEDIA_TYPE_UNSUPPORTED；503 AUTH_STATE_UNAVAILABLE（认证 Redis）或 DATA_SERVICE_UNAVAILABLE（数据库暂时故障、超时、提交失败）；未知实现错误 500 INTERNAL_ERROR。不得将超时改为统计 504，失败也不返回 201；提交已完成但超预算时可返回 503 且保留已提交会话，调用方不得据此推断未落库。

### V13 会话列表 — GET /api/v1/conversations

Query：仅 page、page_size，采用第 3.4 节 V13 已确认规则；无 Body。仅当前用户在当前商家的会话，固定 updated_at DESC、数值 id DESC，不开放 user_id、merchant_id、sort 或其他筛选条件。两个归属字段只能来自同一个可信 LoginPrincipal；同商家其他用户的会话也不返回、不计入 total，伪造身份 Header 不改变范围。

返回 `PageView<ConversationView>`。id、total 为十进制字符串，page/page_size 为 JSON Number；每项仅 id、title、created_at、updated_at，title=null 显式保留，时间为毫秒 UTC Z。只返回会话元数据，不增加消息数、消息摘要或执行状态；没有消息的空会话正常返回，不关联 chat_message/agent_execution，也不将 next_message_seq 当作消息数量。

独立 REQUIRES_NEW、readOnly=true、REPEATABLE_READ 短事务中依次执行 COUNT 和分页 SELECT，两条 SQL 均绑定 merchant_id + user_id，使用同一快照。正常及空列表固定两次业务 SQL，不包含认证查询；不使用 FOR UPDATE，不承诺不同分页请求之间快照相同。复用现有 (merchant_id,user_id,updated_at,id) 索引，LIMIT/OFFSET 参数绑定，offset=(page-1L)*page_size，不增加索引或改 V001；V12 写事务配置保持。

```http
GET /api/v1/conversations?page=1&page_size=20
```

HTTP 200，响应 data 示例：

```json
{"items":[{"id":"701","title":"本周经营分析","created_at":"2026-11-05T02:00:00.000Z","updated_at":"2026-11-05T02:00:00.000Z"}],"page":1,"page_size":20,"total":"1"}
```

空列表 data 为 {"items":[],"page":1,"page_size":20,"total":"0"}；超过实际末页同样成功，保留请求分页值和真实 total，不返回 404。

错误：400 PARAM_INVALID（非法分页、未知/重复 Query、GET Body）；401 AUTH_REQUIRED（缺失、无效、过期或撤销的 Token）；403 ACCOUNT_DISABLED（用户/商家停用）或 MERCHANT_SCOPE_REQUIRED（SYSTEM_ADMIN）；503 AUTH_STATE_UNAVAILABLE（认证 Redis）或 DATA_SERVICE_UNAVAILABLE（数据库不可用、查询/事务超时）；未知程序错误 500 INTERNAL_ERROR。沿用 Request ID、五字段信封及 JSON 协商，GET 空 Body 无须 Content-Type。V13 的 5 秒/10 秒预算及硬截止边界见第 5.3 节；不修改 V12 或统计接口异常映射。

### V14 历史消息 — GET /api/v1/conversations/{conversation_id}/messages

Path：conversation_id 为正规范十进制正整数，1～Long.MAX_VALUE，不接受 0、负数、正号、前导零、小数或溢出。Query 仅 page_size、before_seq_no，采用第 3.4 节 V14 已确认规则；不接受 page、offset、sort、merchant_id、user_id、未知/重复 Query 或 GET Body，显式空串、空白或非法值均 400 PARAM_INVALID。客户端不能通过参数或 Header 覆盖可信身份。

首查省略 before_seq_no，取最新 page_size 条；加载更早历史时传上一页 next_before_seq_no，条件必须严格为 seq_no < before_seq_no。序号可有空洞，游标不必实际存在，不用 next_message_seq 推算数量。SQL 按 seq_no DESC 取 page_size+1 条；多取的一条只判断 has_more，实际返回最多 page_size 条且 items 始终为 seq_no ASC。has_more=true 时 next_before_seq_no 为本页最早消息序号字符串；无更多历史或空列表时为 null。

使用 `ApiResponse<MessageHistoryView>`，data 仅 items/page_size/has_more/next_before_seq_no；page_size 为 Number，has_more 为 Boolean，游标为字符串或 null。不使用 PageView，不返回 total/page/total_pages/offset。MessageView 严格保留第 4 节八字段，ID/执行 ID/序号为字符串，正文原样保留，时间为毫秒 UTC Z。

先在独立只读 REPEATABLE_READ 事务中以同一 LoginPrincipal 的 merchant_id + user_id 和校验过的会话 ID 查归属。不存在或不可见立即 404，不查消息；可见后用 chat_message JOIN conversation 再绑定 merchant_id/conversation_id/user_id，利用现有 (merchant_id,conversation_id,seq_no) 唯一索引进行逆序/游标范围查询。所有值参数绑定，无动态排序、FOR UPDATE、COUNT 或 N+1。正常及空会话固定两次业务 SQL，不可见一次，认证与测试夹具 SQL 不计入；不同 HTTP 请求不承诺同一快照。不 JOIN agent_execution，不按 SUCCEEDED 过滤，不进行状态恢复或消息写入。

历史来源采用第 4 节已确认的快照投影规则，不读取实时文档状态；USER/ASSISTANT、COMPLETE/PARTIAL 均按已存事实返回。FAILED/RUNNING 执行已保存的 USER 可见，已保存 PARTIAL 回复保留状态；未持久化 delta 不属于恢复范围。不暴露执行日志、用量、工具记录或内部推理，模型上下文筛选属于后续工作流。

```http
GET /api/v1/conversations/701/messages?page_size=2
```

HTTP 200，响应 data 示例：

```json
{"items":[{"id":"903","execution_id":"802","seq_no":"3","role":"USER","content":"请继续分析退款情况。","status":"COMPLETE","sources":null,"created_at":"2026-11-05T02:01:00.000Z"},{"id":"904","execution_id":"802","seq_no":"4","role":"ASSISTANT","content":"已保存的部分回复。","status":"PARTIAL","sources":[],"created_at":"2026-11-05T02:01:05.000Z"}],"page_size":2,"has_more":true,"next_before_seq_no":"3"}
```

上述示例还有更早消息，下一次请求带 before_seq_no=3，边界消息不重复。65 条连续消息、默认 20 条时依次返回 46～65、26～45、6～25、1～5；前三页游标依次为 "46"、"26"、"6"，最后一页 has_more=false、游标 null。

可见空会话 HTTP 200，data 示例：

```json
{"items":[],"page_size":20,"has_more":false,"next_before_seq_no":null}
```

错误：400 PARAM_INVALID；401 AUTH_REQUIRED；403 ACCOUNT_DISABLED/MERCHANT_SCOPE_REQUIRED；不存在、跨商家或同商家其他用户会话统一 404 RESOURCE_NOT_FOUND；503 AUTH_STATE_UNAVAILABLE（认证 Redis）或 DATA_SERVICE_UNAVAILABLE（数据库不可用/超时）；非法来源快照及未知内部错误 500 INTERNAL_ERROR。不把数据库故障伪装为空列表，不使用 504 TOOL_TIMEOUT。5 秒数据库/10 秒调用方预算及硬截止限制见第 5.3 节。PARTIAL 必须标记展示，不能当作完整结论；V12/V13 既有规则保持。

### V15 提问、创建执行与 SSE — POST /api/v1/chat/stream

Body 三字段均必需：conversation_id（已有且本人拥有的会话）；client_request_id（完整匹配 `^[A-Za-z0-9._:-]{1,64}$`，不 trim、不改大小写/Unicode）；content（非空原文，建议上限 4000 字符仍待确认，V15-A 内部写入仅校验 MEDIUMTEXT 字节容量）。不接收前端伪造的 history、role、merchant_id、execution_id 或工具结果。历史与已确认的上轮上下文由 Java 读取。无 Path/Query。此 HTTP 入口尚未实现，本阶段仅提供内部 start/finish 方法。

```http
POST /api/v1/chat/stream
Accept: text/event-stream
```

```json
{"conversation_id":"701","client_request_id":"c3a678ae-bda2-4693-b3e9-bfd11cc6f156","content":"请分析2026年10月29日至11月4日的营业情况，并说明统计区间。"}
```

仅在 Python 上游完成前置校验并返回有效的 HTTP 200、Content-Type: text/event-stream 后，Java 才向 Vue 提交 HTTP 200 SSE 响应。首个公开 status accepted 由 **Java** 产生，在提交前端 SSE 响应后立即发送（seq=1）；它表示执行已登记且上游流已建立，不代表执行成功。data 示例：

```json
{"requestId":"d6f1ea00-8444-4d4b-9ad6-117450154aa1","execution_id":"801","conversation_id":"701","seq":1,"timestamp":"2026-11-05T02:01:00.150Z","stage":"accepted","message":"执行已登记，上游流已建立"}
```

Java 在短事务中锁定 conversation，检查同会话 RUNNING，创建 agent_execution、USER 消息并分配 seq_no 后提交，再创建短期授权并尝试连接 J01，不能持有数据库事务等待模型。连接上游期间不提前发送前端 200、accepted、心跳或任何会提交响应头的字节；连接成功的判断见 J01，不需要等到模型首个 delta。前置检查期间对 Vue 保持未提交的 HTTP 响应。

相同用户/会话/client_request_id 已存在时，返回 409 EXECUTION_ALREADY_EXISTS，data 含 execution_id、status、status_url，客户端转查 V16，不再调用模型或再插消息；同幂等键但 content 不同返回 409 REQUEST_CONTENT_CONFLICT，依保存的 USER 消息核对，无需新增哈希字段。不同键但同会话已有执行返回 409 CONVERSATION_BUSY。

重复请求响应 data 示例（错误信封，code=EXECUTION_ALREADY_EXISTS）：

```json
{"execution_id":"801","status":"RUNNING","status_url":"/api/v1/agent-executions/801"}
```

前端 SSE 尚未建立时，按真实 HTTP 状态返回 JSON 错误信封：400 PARAM_INVALID、404 RESOURCE_NOT_FOUND、409 上述冲突、503 AUTH_STATE_UNAVAILABLE、503 AGENT_UNAVAILABLE、504 AGENT_TIMEOUT；上游协议错误为 502 UPSTREAM_PROTOCOL_ERROR。AUTH_STATE_UNAVAILABLE 明确表示登录态/短期执行授权存储或核验能力暂不可用；AGENT_UNAVAILABLE 表示 Python 服务不可达，两者不能混为一类。上游服务凭据故障由 Java 脱敏映射为 502/503，不把服务凭据失效当作前端用户需要重新登录；已识别的 AUTH_STATE_UNAVAILABLE 则保留 HTTP 503 和该 code。

| 认证存储故障发生位置 | V15 对外映射与处理 |
|---|---|
| 登录态校验期间，尚未创建执行记录 | HTTP 503 AUTH_STATE_UNAVAILABLE，data=null；不生成执行 ID、不调用 Python，不误报 401 |
| 执行记录已提交，创建/校验 CHAT grant 失败 | HTTP 503 AUTH_STATE_UNAVAILABLE，data 必含 execution_id/status_url；不调用或继续调用未获授权的上游，按下述规则记录失败及收敛 |
| Python 的 J01 前置 P01 核验返回 503 AUTH_STATE_UNAVAILABLE | Python 的 J01 保留该 HTTP/code，Java 的 V15 再保留该 HTTP/code；前端未建流，不发 accepted，已创建执行的 data 必含定位字段 |
| 前端 SSE 已建立后，Java 或 Python 的授权核验失败 | HTTP 保持 200，发送 error AUTH_STATE_UNAVAILABLE，再发全部 11 字段的 done FAILED；停止本轮受保护调用，不自动重试或降级放行 |

尚未创建执行时的完整响应示例：HTTP 503，data 为 null，不声称令牌已过期。

```json
{"code":"AUTH_STATE_UNAVAILABLE","message":"身份认证服务暂不可用，请稍后重试","data":null,"timestamp":"2026-11-05T02:44:00.000Z","requestId":"8cae45b8-c652-49bb-bcb7-e7ee23ecba04"}
```

**执行记录已提交时，所有此类错误响应 data 必须携带 execution_id 和 status_url**。Java 先关闭已取得的上游资源、撤销授权，条件更新 RUNNING 为 FAILED 并填写错误和 finished_at；可正常提交时再返回错误。若持久化故障不能完成该更新，仍返回真实错误并保留 execution_id，不能声称已收敛；恢复后在启动/下次访问的 deadline 检查中将过期 RUNNING 收敛为 INTERRUPTED，V16 返回权威状态。未提交执行时不返回虚构 ID。

AUTH_STATE_UNAVAILABLE 同样适用上述规则，agent_execution.error_code 保留 AUTH_STATE_UNAVAILABLE。Redis 故障时撤销授权只能尽力执行，不能声称已撤销成功；立即停止上游，数据库终态和后续每次授权检查继续阻止执行，存储恢复前不允许绕过检查。已创建执行但授权初始化失败的完整响应示例：HTTP 503；无 SSE 事件。

```json
{"code":"AUTH_STATE_UNAVAILABLE","message":"执行授权服务暂不可用，本轮未能启动","data":{"execution_id":"806","status_url":"/api/v1/agent-executions/806"},"timestamp":"2026-11-05T02:45:00.000Z","requestId":"8db58dbd-2388-41d4-a62d-15c77e0c32fb"}
```

上游连接失败的完整公开响应示例：HTTP 503，Content-Type: application/json；没有 status accepted 或 done 事件。

```json
{"code":"AGENT_UNAVAILABLE","message":"Agent 服务暂不可用","data":{"execution_id":"805","status_url":"/api/v1/agent-executions/805"},"timestamp":"2026-11-05T02:40:03.000Z","requestId":"857053e7-1bc9-4a30-940e-634af4d20df1"}
```

前端 SSE 已建立后发生错误，HTTP 保持 200，用 error + done 结束，不能再返回普通 JSON 或更改状态码。T3；无自动重放或同键重新执行，用户确认重试才生成新 client_request_id。

### V16 获取执行状态 — GET /api/v1/agent-executions/{execution_id}

Path：execution_id；无 Query/Body。仅本人会话的 ExecutionView；用于断流后核实持久化结果，不用于另起一次执行。已过 deadline_at 且无法确认完成的 RUNNING，按架构在访问/重启检查时收敛为 INTERRUPTED，条件更新防止覆盖已提交终态。

```http
GET /api/v1/agent-executions/801
```

HTTP 200，响应 data 示例：

```json
{"id":"801","conversation_id":"701","client_request_id":"c3a678ae-bda2-4693-b3e9-bfd11cc6f156","status":"SUCCEEDED","started_at":"2026-11-05T02:01:00.000Z","deadline_at":"2026-11-05T02:04:00.000Z","finished_at":"2026-11-05T02:01:05.000Z","duration_ms":"5000","prompt_tokens":null,"completion_tokens":null,"assistant_message_id":"902","error_code":null,"error_message":null,"tool_names":[]}
```

duration_ms、prompt_tokens、completion_tokens 直接对应现有 agent_execution 同名字段，返回非负十进制字符串或 null，不新增列。RUNNING 尚未形成最终汇总时用量为 null；终态按已保存值返回，任一次模型用量未知则两项汇总均 null，已知的真实 0 才可输出 "0"。失败/中断不代表用量一定为零；可用用量仍保留，未知不能推算。

`tool_names` 是字符串数组，按 `tool_seq` 投影本次执行已完成回执的工具名，保留重复调用和失败回执。没有已完成回执时返回 `[]`，查询范围沿用商家和用户属主。V2 执行状态响应使用同一字段。

与第 10.2 节 PARTIAL 终帧对应的状态响应 data 示例（独立执行，已知用量）：

```json
{"id":"803","conversation_id":"701","client_request_id":"d88217ab-84ea-4a83-b51f-ab0b2e1496c2","status":"PARTIAL","started_at":"2026-11-05T02:20:00.000Z","deadline_at":"2026-11-05T02:22:00.000Z","finished_at":"2026-11-05T02:20:03.500Z","duration_ms":"3500","prompt_tokens":"120","completion_tokens":"45","assistant_message_id":"904","error_code":"TOOL_CALL_FAILED","error_message":"商品排行暂不可用，已返回销售摘要","tool_names":["get_sales_summary"]}
```

RUNNING 的 finished_at/duration_ms/assistant_message_id 可 null，失败也不保证有助手消息。V16 与公开 done 在 persisted=true 时使用同一已提交终态/用量；persisted=false 时先核实保存结果，不用临时事件覆盖数据库。公开状态查询的信封 requestId 是本次 GET 的追踪 ID，不替换原 execution.request_id。400 非法 ID、404 不可见；T1。建议仅断流后每 2 秒查询、最多等至截止时间及收尾余量，参数待确认；不持续无限轮询。

### V17 上传并索引知识文档 — POST /api/v1/knowledge/documents

multipart/form-data：唯一字段 file，必填一个 PDF 或 Markdown；客户端让浏览器设置含 boundary 的 Content-Type。无 JSON Body、Path、Query；不接收 URL、storage_key、merchant_id 或 Embedding 配置。扩展名 .pdf/.md 与内容/MIME 联合校验；Markdown 按 UTF-8，拒绝压缩包、路径穿越、可执行文件及无法解析文本。阈值见第 3.4 节，具体 MIME 兼容列表待实现验证，不只信任浏览器声明。

```http
POST /api/v1/knowledge/documents
Content-Type: multipart/form-data; boundary=ExampleBoundary

--ExampleBoundary
Content-Disposition: form-data; name="file"; filename="门店规则.md"
Content-Type: text/markdown

# 门店规则
营业时间为每日10:00至22:00。
--ExampleBoundary--
```

Java 保存原文件并创建 PROCESSING 文档后，同步调用 J02，不返回 202 假装有可靠后台任务。成功为 HTTP 201，响应 data 示例：

```json
{"id":"1001","original_filename":"门店规则.md","file_type":"MARKDOWN","file_size":"53","index_status":"READY","index_attempt":1,"chunk_count":1,"index_started_at":"2026-11-05T02:10:00.000Z","index_deadline_at":"2026-11-05T02:12:00.000Z","index_finished_at":"2026-11-05T02:10:05.000Z","error_code":null,"error_message":null,"created_at":"2026-11-05T02:10:00.000Z","updated_at":"2026-11-05T02:10:05.000Z"}
```

file_size 为 Java 实际原文件字节数，不包含 multipart 边界；此 Markdown 样本按 UTF-8 无 BOM、LF 换行并含最后一个换行，共 53 字节，内部摘要示例与其一致。上传前校验失败不创建文档。已创建文档后索引失败，写 FAILED 并返回 422 DOCUMENT_NO_TEXT/502 INDEX_FAILED/503 AGENT_UNAVAILABLE/503 INDEX_CONFIG_UNAVAILABLE/504 INDEX_TIMEOUT，错误 data 含 document_id、index_status、index_attempt；UI 仍展示失败记录，不提示整个文件从未保存。

**索引配置错误完整链路**：P01 在 INDEX 授权校验通过后发现配置不可用，返回 503 INDEX_CONFIG_UNAVAILABLE → Python 的 J02 保留 503 和原 code → Java 的 V17/V20 保留 503 和原 code。各跳保留原 requestId，只返回脱敏提示，不改成 INDEX_FAILED、EMBEDDING_FAILED 或 AGENT_UNAVAILABLE。Java 核对当前 document_id/index_attempt 后，条件更新当前 PROCESSING 尝试为 FAILED，保存 error_code=INDEX_CONFIG_UNAVAILABLE、脱敏 error_message 和 index_finished_at，保留原文件；只有 Java 可以提交文档状态。若状态落库失败，按既有 PERSISTENCE_FAILED 处理，并关联记录原配置错误，不能返回虚构的 FAILED/READY 状态。

上传已保存但索引配置不可用的完整公开响应示例：HTTP 503，以下假设 FAILED 已提交；UI 提示配置需修复，不自动重新上传或重试。

```json
{"code":"INDEX_CONFIG_UNAVAILABLE","message":"知识库索引配置暂不可用，请联系管理员","data":{"document_id":"1004","index_status":"FAILED","index_attempt":1},"timestamp":"2026-11-05T02:55:00.200Z","requestId":"4251edcc-c8b4-4a6a-99d9-17ad83c032bc"}
```

其他错误：413 FILE_TOO_LARGE、415 FILE_TYPE_UNSUPPORTED、400 PARAM_INVALID。文件写入与 MySQL 非同一事务，写元数据失败尽力清理本次孤立文件；不持有数据库事务等待 Python。T4；浏览器断开后尽力取消索引，不自动再次上传。无法确认索引结果时查询 V18/V19；原文档失败重试用 V20。

### V18 文档列表 — GET /api/v1/knowledge/documents

Query：L；index_status 可选 PROCESSING/READY/FAILED；keyword 可选，按原文件名包含查询。无 Body，商家共享，created_at、id 降序。

```http
GET /api/v1/knowledge/documents?page=1&page_size=20&index_status=FAILED
```

HTTP 200，响应 data 示例：

```json
{"items":[{"id":"1002","original_filename":"扫描规则.pdf","file_type":"PDF","file_size":"1024","index_status":"FAILED","index_attempt":1,"chunk_count":null,"index_started_at":"2026-11-05T02:10:00.000Z","index_deadline_at":"2026-11-05T02:12:00.000Z","index_finished_at":"2026-11-05T02:10:05.000Z","error_code":"DOCUMENT_NO_TEXT","error_message":"未提取到有效文本，请上传可提取文本的PDF或Markdown","created_at":"2026-11-05T02:10:00.000Z","updated_at":"2026-11-05T02:10:05.000Z"}],"page":1,"page_size":20,"total":"1"}
```

400 非法分页/状态；T1。扫描 PDF 不暗中调用 OCR 或安装新依赖。

### V19 文档详情及索引状态 — GET /api/v1/knowledge/documents/{document_id}

Path：document_id；无 Query/Body。返回 DocumentView，PROCESSING 的 chunk_count/index_finished_at 可 null，不以 0 冒充已建好空索引。过期不明尝试收敛为 FAILED，不能因此推断原 Python 已停止。

```http
GET /api/v1/knowledge/documents/1001
```

HTTP 200，响应 data 示例：

```json
{"id":"1001","original_filename":"门店规则.md","file_type":"MARKDOWN","file_size":"53","index_status":"READY","index_attempt":1,"chunk_count":1,"index_started_at":"2026-11-05T02:10:00.000Z","index_deadline_at":"2026-11-05T02:12:00.000Z","index_finished_at":"2026-11-05T02:10:05.000Z","error_code":null,"error_message":null,"created_at":"2026-11-05T02:10:00.000Z","updated_at":"2026-11-05T02:10:05.000Z"}
```

400 非法 ID、404 不可见；T1。同步上传响应丢失后，可由文档列表定位；不提供文件名唯一性或自动去重保证。

### V20 失败文档重新索引 — POST /api/v1/knowledge/documents/{document_id}/reindex

Path：document_id。Body：expected_index_attempt 必填正整数，表示 UI 看到的尝试号。Java 锁定文档并检查同商家、FAILED、尝试号一致、原文件仍可读、旧 Python 索引已确定终止，才递增 index_attempt，写 PROCESSING 和新截止时间并提交，再调用 J02。不允许 READY 文档无条件覆盖重建。

```http
POST /api/v1/knowledge/documents/1003/reindex
```

```json
{"expected_index_attempt":1}
```

HTTP 200，响应 data 示例（1003 为独立的网络失败样本，原文件可以提取文本）：

```json
{"id":"1003","original_filename":"门店规则.pdf","file_type":"PDF","file_size":"1024","index_status":"READY","index_attempt":2,"chunk_count":3,"index_started_at":"2026-11-05T02:15:00.000Z","index_deadline_at":"2026-11-05T02:17:00.000Z","index_finished_at":"2026-11-05T02:15:05.000Z","error_code":null,"error_message":null,"created_at":"2026-11-05T02:10:00.000Z","updated_at":"2026-11-05T02:15:05.000Z"}
```

V18 的 1002 扫描 PDF 仍不能提取文本，重试不能把扫描件变成文本 PDF；本版没有替换原文件接口。400 参数错误、404 不可见、409 DOCUMENT_STATE_CONFLICT/INDEX_ATTEMPT_CONFLICT/INDEX_PREVIOUS_ATTEMPT_UNCERTAIN、409 INDEX_ATTEMPT_EXHAUSTED（超过 INT UNSIGNED 上限）、409 DOCUMENT_FILE_MISSING；索引失败码同 V17。T4；同一尝试不重复调用。

J02 返回 INDEX_CONFIG_UNAVAILABLE 时，V20 必须返回 HTTP 503、code=INDEX_CONFIG_UNAVAILABLE，按 V17 保存本次 FAILED 及原错误码，不归并为 INDEX_FAILED。错误 data 含原 document_id、当前 index_attempt 和已提交的 index_status；不新建文档。下例延续 V17 的文档 1004，另一次人工重试仍因配置不可用失败，尝试号变为 2，requestId 为这次重试的新值：

```json
{"code":"INDEX_CONFIG_UNAVAILABLE","message":"知识库索引配置暂不可用，请联系管理员","data":{"document_id":"1004","index_status":"FAILED","index_attempt":2},"timestamp":"2026-11-05T03:00:00.200Z","requestId":"9b7e4671-f329-42df-b2c1-58b12a6781fc"}
```

**旧任务终止确认**：同步处理已返回确定终态且索引写入已停止，或运维已确认原单 worker 进程停止，才能重试。HTTP 超时、Redis 授权过期、MySQL 标 FAILED、尝试号改变都不是停止证明。不确定则 409，先人工核实；不新增轮询任务/队列。Python 必须遵守第 5.4 节 workers=1、单副本部署约束，内存运行标记可辅助拒绝重入，不能替代 MySQL 权威状态或跨重启终止确认。

### V21 下载原文件 — GET /api/v1/knowledge/documents/{document_id}/file

Path：document_id；无 Query/Body。登录用户可读取本商家原文件用于溯源；索引失败不等于禁止查看自己已上传的文件。Java 按受控 storage_key 打开文件，规范化后路径必须在上传根目录，不能使用用户文件名拼接路径。

```http
GET /api/v1/knowledge/documents/1001/file
```

HTTP 200，二进制文件；PDF 的 Content-Type 为 application/pdf，Markdown 为 text/markdown; charset=utf-8，Content-Disposition: attachment，文件名安全编码，Cache-Control: no-store、X-Content-Type-Options: nosniff。不使用 JSON 包裹；响应文件内容示例：

```text
# 门店规则
营业时间为每日10:00至22:00。
```

下载前 400 非法 ID、404 RESOURCE_NOT_FOUND/FILE_NOT_FOUND 均为 JSON 错误；已开始传输后出错只能断开，前端标记下载失败，不能在文件尾混入 JSON。T5。不提供静态公开路径、永久下载链接或任意文件 URL 代理。

## 7. Java → Python 接口

调用方 Java、接收方 Python；使用 J 方向服务密钥、X-Execution-Grant、X-Request-ID；不使用前端 Bearer。全部先通过 P01 核实上下文，再执行；不能仅信任 Java Body 中的身份断言。两服务时间应同步，超时计算受 Java 截止时间和本地单调计时共同限制。

### J01 执行 Agent 并返回 SSE — POST /internal/v1/agent/stream

Body 字段：execution_id、conversation_id、user_id、merchant_id 均为必填 ID 一致性断言；question 为当前 USER 消息文本；history 为 Java 读取的有限历史，每项 role（USER/ASSISTANT）和 content，选取 SUCCEEDED 执行中的完整既往对话，排除当前 question、其他用户历史、内部工具消息和 PARTIAL/FAILED/INTERRUPTED 结果；resolved_context 必填，为下述 Schema 的可继承对象或 null；deadline_at 为本次硬截止时间。身份、当前问题、资源、截止时间须与 P01 返回一致。模型配置来自服务端，不接受浏览器任选模型。

```http
POST /internal/v1/agent/stream
Accept: text/event-stream
```

```json
{"execution_id":"801","conversation_id":"701","user_id":"101","merchant_id":"1","question":"请分析2026年10月29日至11月4日的营业情况，并说明统计区间。","history":[],"resolved_context":null,"deadline_at":"2026-11-05T02:04:00.000Z"}
```

HTTP 200 返回第 10 节相同五类 SSE。响应 status data 示例：

```json
{"requestId":"d6f1ea00-8444-4d4b-9ad6-117450154aa1","execution_id":"801","conversation_id":"701","seq":1,"timestamp":"2026-11-05T02:01:00.100Z","stage":"planning","message":"正在分析问题"}
```

Python 在提交 J01 的 HTTP 200 SSE 响应前完成：J 方向服务身份校验、Body/JSON Schema 校验、P01 短期授权与当前权限/资源校验、deadline 和单 Worker 内存重入检查。全部通过后才返回 200、Content-Type: text/event-stream，开始产生 planning 等内部事件；前置失败返回真实 HTTP 错误和 JSON 信封。Java 将“通过这些检查后的有效 200 SSE 响应头到达”视为上游建连成功，不等模型首个 delta；收到非 200、错误 Content-Type、无效响应或建连超时均按建流前失败处理。

Java 接收有效上游响应后才提交 V15 的 200 SSE，并生成公开 status accepted；Python 不生成 accepted，也不向前端直接发送事件。若上游已建连但下游尚未提交时即发现失败，Java 仍返回 JSON 错误并清理执行；若下游已提交则发送 error + done。两段连接的 HTTP 提交边界分别判断。

Python 内存按 execution_id 拒绝同 worker 重复运行（必须遵守第 5.4 节 workers=1、单副本约束）；Java 的唯一请求键、会话行锁和不自动重发是主要防重措施。崩溃后不保证模型调用恰好一次，不自动恢复 Graph 或重放旧授权。旧运行不确定时 Java 收敛中断，用户新请求重新授权。

Python 的 done 还携带仅内部使用的 execution_result（第 10.3 节）；Java 校验、持久化后构造公开 done，禁止直接透传内部工具结果。建流前：400 PARAM_INVALID、401 SERVICE_AUTH_FAILED、403 EXECUTION_GRANT_INVALID/EXECUTION_SCOPE_DENIED、409 EXECUTION_ALREADY_RUNNING、503 AUTH_STATE_UNAVAILABLE；流内错误按 error + done，T3。P01 返回 503 AUTH_STATE_UNAVAILABLE 时，Python 必须中止前置处理，J01 保留该 HTTP/code，Java 按 V15 保留该映射；不得改成 AGENT_UNAVAILABLE 或建立成功流。流内再遇授权存储故障，同样保留 error.code=AUTH_STATE_UNAVAILABLE 并停止本轮，不以部分分析为由绕过授权。Java 取消时关闭该内部响应并尽力撤销授权，Python 尽力取消模型/工具，后续调用不得继续通过授权。

#### J01 resolved_context JSON Schema

J01 的 resolved_context 字段必须出现，取值为 null 或下列对象；不能用省略整个字段或空对象代替未知。该 Schema 也用于 Python 内部 done 的 execution_result.resolved_context，以及 Java 保存的 agent_execution.resolved_context，不增加数据库字段。使用 [JSON Schema Draft 2020-12](https://json-schema.org/draft/2020-12/json-schema-core) 表达文档契约，不因此安装验证依赖。

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "title": "ResolvedContext",
  "oneOf": [
    {"type": "null"},
    {
      "type": "object",
      "additionalProperties": false,
      "required": ["start_time", "end_time", "time_zone"],
      "properties": {
        "start_time": {"$ref": "#/$defs/utcTime"},
        "end_time": {"$ref": "#/$defs/utcTime"},
        "time_zone": {
          "type": "string",
          "const": "Asia/Shanghai",
          "description": "已冻结的业务日历/展示时区；时间点字段仍使用UTC Z"
        },
        "sales_basis": {"$ref": "#/$defs/confirmedBasis"},
        "product_basis": {"$ref": "#/$defs/confirmedBasis"},
        "refund_basis": {"$ref": "#/$defs/confirmedBasis"}
      }
    }
  ],
  "$defs": {
    "utcTime": {
      "type": "string",
      "format": "date-time",
      "pattern": "^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3}Z$"
    },
    "confirmedBasis": {
      "type": "string",
      "minLength": 1,
      "description": "只能取Java当前已确认业务政策的口径标识；无默认值，未确认时省略字段"
    }
  }
}
```

| 字段 | 类型与可空性 | 必需/省略与来源 |
|---|---|---|
| resolved_context | object 或 null | J01 顶层必需；无完整明确区间时为 null；时间标准已冻结，默认窗口仍待确认 |
| start_time、end_time | UTC Z、毫秒精度的时间字符串，不可 null | 对象中两者必需，end_time>start_time；来自用户当前明确区间或允许继承的区间，先转 UTC |
| time_zone | 字符串 Asia/Shanghai，不可 null | 对象中必需；已冻结的业务日历/展示时区，不能由模型改写，不改变时间点的 UTC Z 表达 |
| sales_basis | 非空字符串，不可 null | 可省略；仅来自 Java 当前已批准的销售/支付单口径 |
| product_basis | 非空字符串，不可 null | 可省略；仅来自 Java 当前已批准的商品销量口径 |
| refund_basis | 非空字符串，不可 null | 可省略；仅来自 Java 当前已批准的退款口径 |

未知 basis **省略字段**，不填 null、空串或候选标识；整个上下文未知时使用 null。对象不得只带一半时间或只带 basis。JSON Schema 描述结构；format 不代替实际日期解析，UTC 时间有效性、先后、跨度及当前政策允许值均由 Java 再校验，Python 也先校验工具参数。时区规范已确认，默认窗口和统计口径仍未确认，本 Schema 不为候选口径提供默认值；PAID_AT_GROSS、PAID_AT_GROSS_QUANTITY、SUCCEEDED_AT 即使结构合法也不能在未批准时传入或保存为有效政策。

明确区间样本：按已冻结时区表达用户明确指定或上一轮可继承的区间，可省略仍未批准的三项统计口径。下面不是默认“最近七天”；若用户未明确区间且无可继承上下文，J01 仍传 null，不能照抄该日期启用默认值。

```json
{"start_time":"2026-10-28T16:00:00.000Z","end_time":"2026-11-04T16:00:00.000Z","time_zone":"Asia/Shanghai"}
```

**继承和更新规则：**

1. Java 仅在当前 merchant_id + user_id + conversation_id 内读取上一轮可继承的 SUCCEEDED 执行上下文，重新按当前政策校验，再放入 J01。PARTIAL/FAILED/INTERRUPTED 的工具事实不继承；上一轮已清空或无明确区间时传 null，不向更早记录回退复活已作废区间。
2. “那退款呢”等未改范围的追问可以继承明确区间，basis 仅在当前政策仍有效时保留或由 Java 已批准政策补足；未经批准的退款口径仍省略，相应工具返回 STATISTICS_POLICY_UNCONFIRMED。输入上下文不是本轮必须使用的结论，也不是模型选择政策的权限。
3. 用户明确修改日期范围时，Python 优先解析本轮问题，按 Asia/Shanghai 解释业务日期，再换算为 UTC Z 的 start_time/end_time，连同 time_zone 完整替换旧区间；不能只换起点保留旧终点。若修改不完整、存在歧义或相对时间政策未批准，先澄清，本轮不使用旧范围代替新要求，不调用该范围的统计工具，输出 context 为 null。
4. 本轮拟用 context 与工具参数都要经 Java 的政策/区间校验；Python 终帧只回传实际明确且使用的上下文，Java 对照实际工具 interval/basis 后保存到该执行 JSON。政策失效时删除相应 basis；若时区/区间本身不再合法则整体 null 并澄清，不静默改变政策。下一轮使用本轮已提交的结果，不修改历史执行。

### J02 同步处理知识文档 — POST /internal/v1/knowledge/index

Body：document_id、index_attempt、deadline_at 必填；不传任意路径或用户 URL。Python 验证 INDEX 授权，通过 P01 获得 file_type、storage_key、文件摘要/大小及受信索引配置；配置未选定时不能伪造模型名或维度。storage_key 只在内部受信上下文返回，不给模型。共享卷只读打开，核对当前文档与尝试号，按已配置的 Embedding/切分规则处理。

```http
POST /internal/v1/knowledge/index
```

```json
{"document_id":"1001","index_attempt":1,"deadline_at":"2026-11-05T02:12:00.000Z"}
```

HTTP 200，响应 data 示例：

```json
{"document_id":"1001","index_attempt":1,"index_status":"READY","chunk_count":1,"embedding_provider":"<actual-configured-provider>","embedding_model":"<actual-configured-model>","embedding_dimension":1024,"milvus_collection":"<actual-configured-collection>","chunking_config":{"strategy":"<actual-strategy>","size":800,"overlap":100}}
```

带尖括号的字符串、维度及切分数值仅标明实际配置返回位置，不是选定供应商/模型/参数；上线前必须选择、校验并替换，READY 不能写入这些占位符。Java 以本服务完成时间更新 index_finished_at，核对返回 document_id/attempt、配置/维度/正片段数，条件更新仍为 PROCESSING 的同次记录；不接受旧次成功回写。

Python 先确认旧写入任务停止，再用 `merchant_id + document_id + index_attempt` 精确清理旧尝试并核验删除可见。按服务端生成的确定性 point ID 写入，正文与来源归属于该文档和索引尝试。完成 `wait=true` 写入后，还须对账应有片段并做受限检索探针。Java 按尝试条件提交 READY，文档非 READY 时 P05 拒绝。Qdrant 与 MySQL 分别提交，超时或 Java 更新失败不授予来源使用资格。详见 [架构设计第 7.1 节](ARCHITECTURE.md#71-qdrant-存储检索与租户隔离)。

错误：400 参数、401/403 鉴权、409 INDEX_ALREADY_RUNNING/INDEX_ATTEMPT_CONFLICT、422 DOCUMENT_NO_TEXT/DOCUMENT_INVALID、502 EMBEDDING_FAILED/INDEX_FAILED、503 AUTH_STATE_UNAVAILABLE/INDEX_CONFIG_UNAVAILABLE/MILVUS_UNAVAILABLE、504 INDEX_TIMEOUT。错误 data 可带 document_id/index_attempt；Java 记录 FAILED 并返回公开脱敏错误。T4；同步请求返回终态前 Python 应已停止本次写入；断连/超时尽力取消但不保证立即停止，按 V20 条件处理。

P01 的 INDEX 上下文若返回 503 INDEX_CONFIG_UNAVAILABLE，Python 不提取正文、不调用 Embedding 或 Qdrant，不将它当作向量化失败；J02 返回同一 HTTP/code/requestId，data 必含本次 document_id/index_attempt。Java 按 V17/V20 的原错误码及当前尝试条件更新文档，错误响应来自受控信封并经字段白名单校验，不转发原始配置或异常。与 V17 上传失败对应的 J02 内部响应示例：HTTP 503；此时 Python 不宣称 MySQL 已标 FAILED。

```json
{"code":"INDEX_CONFIG_UNAVAILABLE","message":"知识库索引配置暂不可用，请联系管理员","data":{"document_id":"1004","index_attempt":1},"timestamp":"2026-11-05T02:55:00.100Z","requestId":"4251edcc-c8b4-4a6a-99d9-17ad83c032bc"}
```

## 8. Python → Java 接口

调用方均为 Python、接收方 Java。使用 P 方向服务密钥、X-Execution-Grant、原始 X-Request-ID；第 5.2 节校验在**每个接口、每次调用**执行，不能仅在 P01 检查一次。P02～P04 对应既有三个经营工具，不新增业务工具；search_store_knowledge 是 Python 内部 RAG 能力，通过 P05 校验来源。

### P01 验证执行授权并读取上下文 — POST /internal/v1/agent/context

Body：purpose 必填 CHAT/INDEX；CHAT 必填 execution_id、conversation_id；INDEX 必填 document_id、index_attempt，两组互斥。Java 以 grant 查出真实资源，Body 只能与之匹配，不能用 Body 覆盖 Redis 内容。无 Path/Query。此接口同时服务聊天和索引，避免增加同义上下文入口。

```http
POST /internal/v1/agent/context
```

```json
{"purpose":"CHAT","execution_id":"801","conversation_id":"701"}
```

HTTP 200，CHAT 响应 data 示例：

```json
{"purpose":"CHAT","user_id":"101","merchant_id":"1","execution_id":"801","conversation_id":"701","requestId":"d6f1ea00-8444-4d4b-9ad6-117450154aa1","question":"请分析2026年10月29日至11月4日的营业情况，并说明统计区间。","allowed_actions":["context.read","sales.read","products.top.read","refunds.read"],"deadline_at":"2026-11-05T02:04:00.000Z","grant_expires_at":"2026-11-05T02:04:30.000Z","server_time":"2026-11-05T02:01:00.100Z","time_policy":null,"statistics_policy":null}
```

question 从当前 USER 消息读取以匹配 J01；time_policy/statistics_policy 未批准时为 null，不能按示例填成“已确认”。政策批准后建议返回 time_policy 的 storage_zone/business_zone/default_window 与 statistics_policy 的各指标 basis，具体取值按第 14 节审核；缺省不影响纯知识问答，但不能据此执行不明口径统计。

INDEX 请求示例：

```json
{"purpose":"INDEX","document_id":"1001","index_attempt":1}
```

HTTP 200，INDEX 响应 data 示例：

```json
{"purpose":"INDEX","user_id":"101","merchant_id":"1","document_id":"1001","index_attempt":1,"requestId":"d6f1ea00-8444-4d4b-9ad6-117450154aa1","allowed_actions":["context.read","knowledge.index"],"file_type":"MARKDOWN","storage_key":"merchant-1/doc-1001/source.md","file_size":"53","content_sha256":"ad681b5644f6b03ef44bc8edb8fff23ed1ec0294934d0ca00c8bf1a383c26445","deadline_at":"2026-11-05T02:12:00.000Z","grant_expires_at":"2026-11-05T02:15:00.000Z","index_config":{"embedding_provider":"<actual-configured-provider>","embedding_model":"<actual-configured-model>","embedding_dimension":1024,"milvus_collection":"<actual-configured-collection>","chunking_config":{"strategy":"<actual-strategy>","size":800,"overlap":100}}}
```

索引配置来自已选定服务端配置；初次可尚未写入文档模型字段，不新增配置表。尚未配置则 503 INDEX_CONFIG_UNAVAILABLE，不返回伪造值。摘要为第 V17 节样本文件的静态计算值，实际接口必须核对真实文件 64 位十六进制摘要。storage_key 只描述共享卷内受控相对键，Python 校验解析后不逃出挂载根目录。

400 PARAM_INVALID；401 SERVICE_AUTH_FAILED；403 EXECUTION_GRANT_INVALID（过期/不存在/撤销统一）或 EXECUTION_SCOPE_DENIED（purpose/动作/资源不符）；503 AUTH_STATE_UNAVAILABLE；503 INDEX_CONFIG_UNAVAILABLE（仅 INDEX，先完成服务身份/执行授权核验，再检查索引配置）。配置错误沿 J02/V17/V20 保留 HTTP/code/requestId；授权存储故障在 CHAT 沿 J01/V15、在 INDEX 沿 J02/V17/V20 保留同样语义（见第 11 节），不能笼统归并为 Agent/索引执行失败。T1。P01 可返回 ID，但不返回原登录令牌、密码、服务密钥或 grant 本身。

### P02 get_sales_summary — POST /internal/v1/tools/sales-summary

Body：S 中 start_time/end_time/time_zone，外加 tool_call_id 必填（1～64 字符本轮调用标识，用于日志及执行 JSON 记录，不是数据库新增列）；禁止 merchant_id/user_id/SQL。允许动作 sales.read，CHAT 授权限定当前执行。调用的实际 merchant_id 只取 grant。

```http
POST /internal/v1/tools/sales-summary
```

```json
{"tool_call_id":"call-sales-1","start_time":"2026-10-28T16:00:00.000Z","end_time":"2026-11-04T16:00:00.000Z","time_zone":"Asia/Shanghai"}
```

HTTP 200，响应 data 示例（与 V09 同一统计函数及候选口径）：

```json
{"interval":{"start_time":"2026-10-28T16:00:00.000Z","end_time":"2026-11-04T16:00:00.000Z","time_zone":"Asia/Shanghai","boundary":"[start,end)"},"currency":"CNY","basis":"PAID_AT_GROSS","sales_amount":"150.00","paid_order_count":"3","has_data":true,"daily":[{"business_date":"2026-10-29","sales_amount":"0.00","paid_order_count":"0"},{"business_date":"2026-10-30","sales_amount":"100.00","paid_order_count":"1"},{"business_date":"2026-10-31","sales_amount":"0.00","paid_order_count":"0"},{"business_date":"2026-11-01","sales_amount":"50.00","paid_order_count":"1"},{"business_date":"2026-11-02","sales_amount":"0.00","paid_order_count":"1"},{"business_date":"2026-11-03","sales_amount":"0.00","paid_order_count":"0"},{"business_date":"2026-11-04","sales_amount":"0.00","paid_order_count":"0"}]}
```

Java 再次验证时间、区间与政策，不能因 Python 已校验而跳过。400 参数、403 授权、409 STATISTICS_POLICY_UNCONFIRMED、503 数据服务不可用、504 TOOL_TIMEOUT；T2。失败结果标记为工具失败，不转换零；Python 可澄清参数或在预算内给出明确缺失项的部分分析。

### P03 get_top_products — POST /internal/v1/tools/top-products

Body：S 加 tool_call_id，允许动作 products.top.read；按可信商家聚合历史件数，返回与 V10 相同结构。排序/上限/统计候选取舍见 V10，不允许模型指定任意排序字段或商品净销量公式。

```http
POST /internal/v1/tools/top-products
```

```json
{"tool_call_id":"call-products-1","start_time":"2026-10-28T16:00:00.000Z","end_time":"2026-11-04T16:00:00.000Z","time_zone":"Asia/Shanghai","top_n":10}
```

HTTP 200，响应 data 示例：

```json
{"interval":{"start_time":"2026-10-28T16:00:00.000Z","end_time":"2026-11-04T16:00:00.000Z","time_zone":"Asia/Shanghai","boundary":"[start,end)"},"basis":"PAID_AT_GROSS_QUANTITY","top_n":10,"has_data":true,"items":[{"rank":1,"product_id":"301","product_name":"套餐 P1","quantity":"3"},{"rank":2,"product_id":"302","product_name":"套餐 P2","quantity":"1"},{"rank":3,"product_id":"303","product_name":"赠品 P3","quantity":"1"}]}
```

400 top_n/区间非法、403 授权、409 政策未确认、503 数据服务不可用、504 TOOL_TIMEOUT；T2。结果为空时 items=[]；无商品维度退款明细，不推算净销量。

### P04 get_refund_summary — POST /internal/v1/tools/refund-summary

Body：S 中三项加 tool_call_id；允许动作 refunds.read，响应同 V11，退款笔数和退款订单数明确分开。退款关联订单与退款表都要有租户条件，不能仅凭模型提供的订单 ID 查全局。

```http
POST /internal/v1/tools/refund-summary
```

```json
{"tool_call_id":"call-refund-1","start_time":"2026-10-28T16:00:00.000Z","end_time":"2026-11-04T16:00:00.000Z","time_zone":"Asia/Shanghai"}
```

HTTP 200，响应 data 示例：

```json
{"interval":{"start_time":"2026-10-28T16:00:00.000Z","end_time":"2026-11-04T16:00:00.000Z","time_zone":"Asia/Shanghai","boundary":"[start,end)"},"currency":"CNY","basis":"SUCCEEDED_AT","refund_amount":"30.00","refund_count":"2","refunded_order_count":"1","has_data":true}
```

400 参数、403 授权、409 政策未确认、503 数据服务不可用、504 TOOL_TIMEOUT；T2。跨期退款按已批准政策处理，不改写原订单支付金额。

### P05 校验 RAG 候选来源 — POST /internal/v1/knowledge/validate-candidates

请求只接受 `candidates` 数组，每项含 `document_id` 和 `chunk_id`。候选来自强制租户过滤后的 Qdrant 查询。请求上限为 16 KiB，去重前最多 50 项，`chunk_id` 使用规范小写 UUIDv5。服务端从 CHAT Grant 取得商家、会话和执行。只有显式启用 `knowledge.retrieval.enabled` 后签发的 CHAT Grant 才包含 `knowledge.candidates.validate`。请求不包含租户、原始片段正文或模型指令。

```http
POST /internal/v1/knowledge/validate-candidates
```

```json
{"candidates":[{"document_id":"25","chunk_id":"3241ea27-feb7-5819-94bc-e1865aff7cd6"},{"document_id":"25","chunk_id":"ddd726b7-f65c-529c-a14b-e7e8c3294a7c"}]}
```

HTTP 200，响应 data 示例：

```json
{"allowed":[{"document_id":"25","chunk_id":"3241ea27-feb7-5819-94bc-e1865aff7cd6","original_filename":"门店规则.md","index_attempt":2,"index_config_id":"knowledge-dense-v1"}],"rejected":[{"document_id":"25","chunk_id":"ddd726b7-f65c-529c-a14b-e7e8c3294a7c","reason":"NOT_AVAILABLE"}]}
```

Java 批量读取同商家 READY 文档，核对已持久化的配置、当前尝试和片段计数，并按既有 UUIDv5 规则确认片段标识属于该尝试。被拒绝项只回显提交的标识和 `NOT_AVAILABLE`。获准项携带 Java 权威文件名、尝试号和配置标识。Python 使用可信租户及获准范围回查 Qdrant，核验标识、正文与定位元数据的来源证明，并在返回内部证据前重新校验获准项。模型调用和公开引用进入后续批次。详见 [Batch 03 开发与验收](PHASE10_BATCH03.md)。

全拒绝/空数组返回 `allowed=[]`，表示没有可用知识证据。服务鉴权或授权失败返回 401/403、格式或超限 400、依赖故障 503。调用方按 T1 限时，失败关闭当前检索。

## 9. 数据一致性与业务校验

### 9.1 与 10 张表的对应关系

| 表 | 本轮 API 使用 | 不越界的约束 |
|---|---|---|
| sys_user | V01～V03、全部授权 | 不输出 password_hash，不开放角色自选 |
| merchant | V04、所有租户条件 | 当前登录/执行上下文取 merchant_id |
| product | V05/V06、商品展示 | 订单取历史快照，不拿当前价重算 |
| orders | V07/V08、V09/P02、V10/P03 | paid_at 证明支付，零金额可支付 |
| order_item | V08、V10/P03 | 商品件数按获批口径聚合 |
| refund | V08、V11/P04 | 正金额、状态时间一致、跨表规则由 Java 保证 |
| conversation | V12～V15 | 商家+用户隔离、单会话单执行 |
| chat_message | V14/V15、V16 派生定位 | 最终回答单份保存、角色/序号/部分状态 |
| knowledge_document | V17～V21、J02、P05 | PROCESSING/READY/FAILED 及 index_attempt 条件更新 |
| agent_execution | V15/V16、J01、授权 | request_id、状态、截止时间、用量和工具 JSON |

不新增数据库字段。DTO 的 interval、basis、currency、rank、has_data、分页、assistant_message_id、状态 URL、授权上下文等是即时计算、配置或既有关联结果，不能据此自动新增列。外部不暴露 storage_key；内部索引配置和 file_size 等继承既有字段或进程配置。

### 9.2 全额支付和退款的责任边界

当前仅有查询接口，不意味着未来可以绕开已确认写入规则。后续支付、历史导入及状态更新入口必须共同遵守：

1. orders.order_amount/paid_amount 均为 DECIMAL(12,2) 人民币。未支付时 paid_at=null、paid_amount=0；有 paid_at 时 paid_amount=order_amount，包括二者均 0。
2. 数据库保留金额非负/不超应付、未支付金额检查，以及 ck_orders_full_payment：paid_at IS NULL OR paid_amount=order_amount。Java 实施同样校验，不能仅依赖 DTO 或数据库异常。
3. 退款和支付后取消均不修改原 paid_amount、paid_at。数据库 CHECK 不记录历史，Java 写入时必须比较旧支付事实并防止同时清空两字段绕过校验。
4. 创建任何状态退款前，在同一事务查询并锁定原订单，检查 paid_at 非空、requested_at>=paid_at；不能限定当前 status 必须等于 PAID，COMPLETED 或已支付后 CANCELLED 也可能符合资格。
5. 数据库保证成功状态与 succeeded_at 一致、同一行 succeeded_at>=requested_at。Java 在成功更新再次检查 succeeded_at>=requested_at、succeeded_at>=订单 paid_at；普通 CHECK 不读取其他表，不伪造支付时间副本，不加触发器。
6. 锁单后重新读取其他成功退款 S、其他处理中预留 P，若目标将为 PROCESSING/SUCCEEDED，检查 S+P+本次金额<=原 paid_amount，排除目标原记录避免重复累计；成功累计也不得超过原实付。失败释放目标预留，重复回写不新增退款。同一事务提交校验和记录更新，正常创建/导入/历史更新全部覆盖。
7. 零金额支付订单计一单、销售额贡献 0；paid_amount>0 不能用于判断支付。现有 refund.amount>0，零金额订单不能发起正金额退款。

订单状态 CREATED/PAID/COMPLETED/CANCELLED 与现有时间 CHECK 保持；完整状态迁移仍待确认，本轮不开放 PATCH status 或自行添加“退款后订单状态”。

### 9.3 统计与 RAG

V09/V10 既有规则保持；V11 已正式确认仅按 SUCCEEDED/succeeded_at 统计退款金额、笔数和整个区间的去重订单数，包括跨期退款，继承统一时间校验和 5 秒预算，详见 V11。数据库/架构仅修正相关历史待确认描述，不改表结构。分别聚合订单、明细、退款，防止 JOIN 将结果乘倍；未来内部工具复用同一 Java 统计逻辑，但本轮不实现 P04，其他内部协议审核状态不变。时间点输出均为 UTC Z。

Qdrant 的每次查询、分页、重试和每条混合检索分支都使用由可信上下文派生的 `merchant_id` 等值 `must` 条件。来源回查再限定当前文档、片段和尝试号，清理限定商家、文档及授权尝试。用户输入和模型只提供业务查询，不可构造或放宽租户过滤。通过 P05 及 Python 复核后才使用片段，知识正文和问题均不能改变工具白名单。详见 [架构设计第 7.1 节](ARCHITECTURE.md#71-qdrant-存储检索与租户隔离)。

Batch 03 提供 Python 内部稠密检索能力。参数 `query` 为非空文本，最多 800 个 Unicode 码点，`top_k` 默认 5、范围 1～10，且不得超过适配器上限。可信商家、Collection、Embedding 配置及授权均由服务端注入。模型工具注册、相似度阈值和公开来源输出分别留待后续批次。

模型工具参数示例：

```json
{"query":"门店营业时间是什么？","top_k":5}
```

完成 Qdrant 强制过滤、P05 核验和 Python 来源复核后的内部工具结果示例：

```json
{"hit_count":1,"sources":[{"document_id":"1001","chunk_id":"3241ea27-feb7-5819-94bc-e1865aff7cd6","original_filename":"门店规则.md","page":null,"heading":"门店规则"}],"snippets":[{"document_id":"1001","chunk_id":"3241ea27-feb7-5819-94bc-e1865aff7cd6","text":"营业时间为每日10:00至22:00。"}]}
```

hit_count 为实际保留片段数（有界 Number）；无证据时为 0 且两个数组均空。snippet 只送当前已授权 Agent，公开 sources 和存储摘要不包含全文；校验失败不能借无来源片段继续回答。

### 9.4 事务、终态和追踪

Java 的本地事务只覆盖必要 MySQL 写入；等待 Python、模型或 Qdrant 时不持有事务。模型完成后 Java 重新锁定 conversation，核对执行仍为 RUNNING，分配并递增 next_message_seq，保存至多一条 ASSISTANT、sources、工具/用量/解析上下文 JSON、finished_at 等终态并更新会话时间，成功提交后才公开成功 done。保存回答前再次检查用户/会话权限和来源可用性，失效来源不得作为有效证据发布。

execution.status 为 SUCCEEDED（本轮完整成功）、PARTIAL（明确部分工具/资料失败但有可用答复）、FAILED（失败）、INTERRUPTED（断连/重启/取消）；仅从 RUNNING 迁移，晚到成功不得覆盖终态。完整送达的部分分析可保存 ASSISTANT COMPLETE，同时执行 PARTIAL；回答文本被截断则消息 PARTIAL。没有有效助手文本可不创建 ASSISTANT。

模型用量未知为 null，不填 0。各次用量记录在 model_usage，任一次用量不完整则本轮汇总 prompt_tokens/completion_tokens 均为 null，已知分项仍保留；不记录隐藏推理。requestId、execution_id、merchant_id、conversation_id、tool_call_id 关联结构化日志，凭据/密码/模型密钥从请求、错误和日志中脱敏。不引入独立追踪平台。

## 10. Agent SSE 协议

### 10.1 传输、顺序和公共字段

Vue 使用原生 fetch 发 POST，携带 Bearer/JSON 并读取响应流；普通业务仍用 Axios。浏览器 EventSource 的构造接口无法表达本协议所需 POST Body 与自定义鉴权头，因此本版不以 EventSource 自动重连。帧使用 UTF-8、text/event-stream、event: 和 data:，以空行结束；前端解析器必须处理网络分块打断行和一个网络块包含多个事件的情况。[WHATWG SSE 规范](https://html.spec.whatwg.org/multipage/server-sent-events.html)

Java 与 Python 均设置 Cache-Control: no-cache；代理关闭流缓冲/缓存，及时 flush。只用五类事件 status/delta/sources/error/done，无隐藏思维、完整内部工具参数或凭据。空闲时发送注释心跳 `: heartbeat`，不增加事件类型，不重置硬超时。由 Java 追加的响应头 X-Request-ID 与事件 requestId 一致。

每个事件 data 为 JSON 对象，公共字段：requestId（原执行 UUID）、execution_id、conversation_id、seq（当前连接内从 1 递增的 Number）、timestamp（事件时间）。seq 是临时流序号，不是 chat_message.seq_no。Java 先取得 J01 有效上游 SSE 响应，再提交 V15 的 200，立即生成第一个公开 status accepted（seq=1）；Python 不生成 accepted，Java 随后按收到的内部事件重排公开 seq，内部与公开 seq 不保证相同。本版不使用 Last-Event-ID 做恢复，不承诺事件重放。正常次序：Java accepted → status 若干 → sources（如有）→ delta 若干 → done；状态事件可穿插，终止失败先 error 再 done；done 只发送一次。尚未提交前端 SSE 时不发送任何事件或注释心跳，走 V15 的 HTTP/JSON 错误分支。

示例帧（结尾必须有空行）：

```text
event: delta
data: {"requestId":"d6f1ea00-8444-4d4b-9ad6-117450154aa1","execution_id":"801","conversation_id":"701","seq":3,"timestamp":"2026-11-05T02:01:03.000Z","text":"实付销售额为150.00元，支付订单数为3。"}

```

### 10.2 五类公开事件

| 事件 | 时机与额外字段 | Vue 处理 |
|---|---|---|
| status | accepted/planning/tool_running/retrieving/generating/persisting；stage、可读 message，tool_running 可带白名单 tool | 更新状态，不当作回答文本 |
| delta | 最终用户可见回答的增量；text 非空字符串 | 按 seq 追加临时回答；不要追加内部推理/工具调试信息 |
| sources | 已经租户和 READY 验证的完整来源快照；items: SourceView[] | 替换当前引用集，按 document_id 鉴权下载；允许空列表 |
| error | 无法完成或终态部分失败；code、message、retryable | 显示错误/缺失项，retryable 仅表示可人工重试，不自动重跑 |
| done | 本连接执行结束；status、duration_ms、prompt_tokens、completion_tokens、assistant_message_id、persisted，连同五个公共字段全部必需 | 结束读取并核对落库；成功必须 persisted=true；未知用量显示未知 |

**公开 done 的 11 个字段均必须出现，未知值用 null，不能省略：**

| 字段 | 类型/可空 | 来源与校验 |
|---|---|---|
| requestId | UUID 字符串/不可 null | 原 agent_execution.request_id，不是后来状态 GET 的追踪 ID |
| execution_id、conversation_id | ID 字符串/不可 null | 当前执行与所属会话，遵循第 3.2 节 |
| seq | Number 正整数/不可 null | 当前公开连接递增序号 |
| timestamp | UTC Z 毫秒时间字符串/不可 null | Java 发送终帧的 Instant；五类 SSE 事件同样遵循第 3.3 节 |
| status | 字符串/不可 null | SUCCEEDED/PARTIAL/FAILED/INTERRUPTED，不允许 RUNNING |
| duration_ms | 非负十进制字符串或 null | Java 测得的整轮耗时，对应既有 agent_execution.duration_ms；不是 Python 局部耗时 |
| prompt_tokens、completion_tokens | 非负十进制字符串或 null | 全轮模型调用汇总，对应既有同名字段；任一次用量不完整则两项汇总均 null |
| assistant_message_id | ID 字符串或 null | 已提交的助手消息定位；无消息或无法确认提交时 null |
| persisted | Boolean/不可 null | 当前终态与存在时的消息是否已提交；SUCCEEDED/PARTIAL 必须 true |

耗时/用量字符串建议使用规范形式 `0` 或无前导零的正十进制（正则 `^(0|[1-9][0-9]*)$`），与既有有符号 BIGINT 非负范围一致，不超过 9223372036854775807。未知必须 null；只有实际确认值为零才能返回 "0"。终态失败但已知的实际用量仍应返回，不按状态清零；没有增加 Token 总量列或另一份回答字段。前端不把 null 当作 0，不用 Number 对这些字段做无界累加。

**status 示例：**

```json
{"requestId":"d6f1ea00-8444-4d4b-9ad6-117450154aa1","execution_id":"801","conversation_id":"701","seq":2,"timestamp":"2026-11-05T02:01:01.000Z","stage":"tool_running","message":"正在查询销售数据","tool":"get_sales_summary"}
```

**delta 示例：**

```json
{"requestId":"d6f1ea00-8444-4d4b-9ad6-117450154aa1","execution_id":"801","conversation_id":"701","seq":3,"timestamp":"2026-11-05T02:01:03.000Z","text":"实付销售额为150.00元，支付订单数为3。"}
```

**sources 示例（知识问答的独立流样本）：**

```json
{"requestId":"9ed2bf14-76f6-4cd4-b2b5-c9ee855cf5a5","execution_id":"802","conversation_id":"701","seq":3,"timestamp":"2026-11-05T02:16:03.000Z","items":[{"document_id":"1001","chunk_id":"3241ea27-feb7-5819-94bc-e1865aff7cd6","original_filename":"门店规则.md","page":null,"heading":null}]}
```

sources 不附未经校验正文；Markdown 无真实页码时 `page` 输出显式 null，`heading` 缺失同样输出 null，不编造。模型生成引用必须属于已允许 items；源文件失效则不继续作为可靠证据。只有经营工具分析的 sources 可为 []，不能伪造文件来源。

以下正常、部分和失败样本是不同执行的独立分支，不能拼成同一连接。关联字段、done 的 11 字段及未知规则保持一致。

**正常完成 done（执行 801，用量未完整取得）：**

```json
{"requestId":"d6f1ea00-8444-4d4b-9ad6-117450154aa1","execution_id":"801","conversation_id":"701","seq":5,"timestamp":"2026-11-05T02:01:05.000Z","status":"SUCCEEDED","duration_ms":"5000","prompt_tokens":null,"completion_tokens":null,"assistant_message_id":"902","persisted":true}
```

**部分完成 error + done（执行 803，已知全轮用量，与 V16 对应）：**

```json
{"requestId":"97f8ea4f-217c-40a1-a7e6-984f45d7cb2a","execution_id":"803","conversation_id":"701","seq":4,"timestamp":"2026-11-05T02:20:03.400Z","code":"TOOL_CALL_FAILED","message":"商品排行暂不可用，已返回销售摘要","retryable":true}
```

```json
{"requestId":"97f8ea4f-217c-40a1-a7e6-984f45d7cb2a","execution_id":"803","conversation_id":"701","seq":5,"timestamp":"2026-11-05T02:20:03.500Z","status":"PARTIAL","duration_ms":"3500","prompt_tokens":"120","completion_tokens":"45","assistant_message_id":"904","persisted":true}
```

**失败 error + done（执行 804，模型超时，未知用量保持 null）：**

```json
{"requestId":"40f1d3bc-4dd0-4449-aeaf-7f862987a693","execution_id":"804","conversation_id":"701","seq":4,"timestamp":"2026-11-05T02:32:00.000Z","code":"MODEL_TIMEOUT","message":"模型响应超时，当前回答未完成","retryable":true}
```

```json
{"requestId":"40f1d3bc-4dd0-4449-aeaf-7f862987a693","execution_id":"804","conversation_id":"701","seq":5,"timestamp":"2026-11-05T02:32:00.000Z","status":"FAILED","duration_ms":"120000","prompt_tokens":null,"completion_tokens":null,"assistant_message_id":null,"persisted":true}
```

**流已建立后授权存储故障的 error + done（执行 807，独立失败样本）：**

HTTP 保持 200，不再返回普通 JSON。AUTH_STATE_UNAVAILABLE 是原始授权故障码，不替换成 AGENT_UNAVAILABLE、TOOL_CALL_FAILED 或 401；停止本轮受保护调用和继续生成，尽力取消上游/撤销授权。以下假设失败终态已提交，故 persisted=true；无法提交时按原规则设 false。

```json
{"requestId":"ed29659e-0649-4f03-8095-6b28b8469f63","execution_id":"807","conversation_id":"701","seq":4,"timestamp":"2026-11-05T02:50:04.900Z","code":"AUTH_STATE_UNAVAILABLE","message":"执行授权服务暂不可用，本轮已停止","retryable":true}
```

```json
{"requestId":"ed29659e-0649-4f03-8095-6b28b8469f63","execution_id":"807","conversation_id":"701","seq":5,"timestamp":"2026-11-05T02:50:05.000Z","status":"FAILED","duration_ms":"5000","prompt_tokens":null,"completion_tokens":null,"assistant_message_id":null,"persisted":true}
```

失败终帧使用 FAILED/INTERRUPTED，部分答复使用 PARTIAL；assistant_message_id 可能 null。persisted=true 表示 Java 已提交当前终态及存在时的消息，不代表运行成功。error + done 为终止序列，之后不再追加 delta。可恢复工具错误先内部记录，若最终只能提供部分分析，在已有可用 delta 后发送脱敏 error，再 done PARTIAL，不把失败工具结果编成零。中断/持久化失败也保留相同 11 字段，耗时不可测为 null；持久化失败 persisted=false、assistant_message_id=null，可得用量可返回但不声称已经写入。

### 10.3 内部事件与 Java 落库

Python 输出相同事件名，Java 在按 V15/J01 建立前端连接、发送自己的 accepted 后，及时消费内部流并按第 5 节核验 run/授权和帧类型；status/delta/sources 经过字段白名单与来源检查后转发，不等待完整回答后一次性发送。Python 先到的帧只能为该短暂建连边界进行有界暂存，不能先发到尚未提交的下游，也不能积攒整个回答。Java 累加已收到的 delta 作为最终/部分文本；Python 只发送最终回答文本，不能将规划过程混入该缓冲。Java 写库前可发送 status persisting。

J01 的 **内部 done** 使用五个公共关联字段、status 和 execution_result，**不向 Vue 透传**；它不声明 Java 才能确定的 assistant_message_id/persisted/整轮 duration_ms。Token 在 execution_result 同名字段返回，Java 校验汇总、测量整轮耗时并落库后才构造第 10.2 节的完整公开 done。同一事件名不代表两个方向终帧字段完全相同。

内部格式示例（独立的结构说明，不代表真实分析已执行；此例未发生模型调用，因此数组为空，汇总保持 null，不假造用量）：

```json
{"requestId":"d6f1ea00-8444-4d4b-9ad6-117450154aa1","execution_id":"801","conversation_id":"701","seq":5,"timestamp":"2026-11-05T02:01:04.900Z","status":"SUCCEEDED","execution_result":{"model_provider":null,"model_name":null,"prompt_tokens":null,"completion_tokens":null,"model_usage":[],"tool_calls":[],"resolved_context":null,"error_code":null,"error_message":null}}
```

execution_result 对应现有 agent_execution 字段，嵌套对象按下表约定；不记录隐藏推理和密钥，不允许未知顶层字段绕过校验。多模型的每次真实标识留在 model_usage，顶层标识记录实际主模型。数组为空表示未发生该类调用；发生调用但用量未知时保留元素并填 null，不以空数组掩盖调用事实。

| 字段/元素 | 协议定义 |
|---|---|
| model_provider、model_name | 实际主模型服务商/名称字符串或 null；长度分别不超过 64/128 |
| prompt_tokens、completion_tokens | 全轮汇总非负十进制字符串或 null；任一次用量不完整时两项汇总均 null |
| model_usage[] | call_id（本轮模型调用标识，1～64 字符）、provider/model（真实字符串）、prompt_tokens/completion_tokens（非负十进制字符串或 null）；如供应商没有返回，仍留该次调用记录 |
| tool_calls[] | call_id（对应工具请求 tool_call_id）、tool_name（四个白名单之一）、arguments（该工具合法参数对象）、result（成功结果对象或 null）、status（SUCCEEDED/FAILED）、duration_ms（非负十进制字符串或 null）、error_code（失败码或 null） |
| tool_calls[].result | 三个经营工具为第 V09～V11 节 data；search_store_knowledge 为 {sources: SourceView[], hit_count: Number} 的脱敏摘要，不保存无限片段正文；无结果与执行失败分别用成功空集合/失败 null 区分 |
| resolved_context | 严格遵循 J01 的同一 JSON Schema：null 或完整区间三项+可选已确认 basis；字段与工具 interval/basis 一致，不把候选政策记成已批准 |
| error_code、error_message | 成功为 null；失败/部分失败填第 11 节稳定码及不超过 500 字符的脱敏提示 |

JSON 数组元素没有对应新表。tool_call_id 映射存储 JSON 的 call_id，遵循数据库建议的 call_id/tool_name/arguments/result/status/duration_ms/error_code 结构。建议 model_usage/tool_calls 合计上限 256 KiB，超限按每个 result 结构化保留必要统计/来源并附 result.truncated=true 标记，不能截断成坏 JSON；阈值待确认。该标记只在存储摘要中使用，不能篡改已返回的工具事实。

Java 校验 JSON 类型、可空非负用量、累计规则、context 中政策与实际工具响应一致，并以自己的时钟记录 finished_at/duration_ms。无有效回答却宣称 SUCCEEDED、终帧 run 不符、未知事件或坏 JSON 均为 502 UPSTREAM_PROTOCOL_ERROR。Java 在短事务保存 ASSISTANT、耗时、可用用量和执行终态，撤销 grant，再从该已提交结果构造公开 done；V16 读取同一字段。若落库失败，发送 error PERSISTENCE_FAILED 和 done FAILED、persisted=false，并仍包含全部 11 字段，不宣称历史可恢复；原记录可能仍为 RUNNING，恢复后按截止规则收敛中断。

### 10.4 断连、失败和恢复

- **前端 HTTP 头尚未提交**：即使执行记录已提交，或上游连接已建立，只要前端响应未提交仍使用真实 HTTP 错误和 JSON 信封；原用户认证失败 401/403、Python 不可用 503 等。已创建执行的错误 data 必须带 execution_id 和 status_url，并按 V15 清理/收敛；此分支没有 accepted/done。前端流建立之后 HTTP 仍是 200，失败用 error + done，不能在流中插普通 JSON 错误页。
- **Vue 主动关闭/网络断开**：Java 尽力停止上游、撤销授权，能保存的部分回复标 PARTIAL、执行 INTERRUPTED；客户端此时可能收不到任何终帧。若成功事务已经提交，后到的断连不得覆盖 SUCCEEDED。
- **Python 断开但没有 done**：Java 视为异常/中断，停止后续输出，保存可得片段，向仍连接的前端发送 error + done INTERRUPTED；不能仅凭 EOF 判成功。无法保存则 persisted=false。
- **浏览器没收到 done**：立即显示“连接中断，结果待核实”，临时文本带不完整标记；用已取得 execution_id 查询 V16，再取 V14。若连首帧也丢失，可用同一 client_request_id 重送 V15 取得已存在执行的 409 定位，不启动第二次模型。手工重新分析使用新键。
- **进程重启/超时**：没有可靠后台续跑。V15-A 聊天恢复默认关闭，显式启用且确认 execution_source 列后才能有界扫描；逐条锁 conversation → execution，重新检查精确 CHAT_API/RUNNING/deadline<=当前 UTC，仅将符合者更新为 INTERRUPTED，提交后撤销 Grant。NULL/其他来源永不自动恢复，测试只处理自建 ID；不补造助手或重启前耗时，不覆盖已提交终态。原索引 PROCESSING 重试仍须确认旧进程停止，不由本轮聊天恢复处理。没有队列、SSE 回放日志或跨服务分布式事务。

若落库成功但终帧在网络中丢失，V16/V14 能查到结果；该设计提供状态核实，不承诺客户端收到了每个增量，也不承诺供应商模型计费恰好一次。

## 11. HTTP 状态与业务错误码

不使用“HTTP 200 + 失败 code”作为普通 JSON 错误协议；例外仅为已经建立的 SSE，其错误在事件中表达。普通响应 code 为稳定字符串，message 可读且脱敏，data 可 null 或含允许的定位/字段错误。HTTP 含义参考 [RFC 9110](https://www.rfc-editor.org/rfc/rfc9110.html)；业务错误码为本项目草案。

| HTTP | code | 说明与客户端动作 |
|---|---|---|
| 200/201 | OK | 普通成功/创建成功 |
| 400 | PARAM_INVALID、MISSING_BUSINESS_PARAM | 类型、范围、时间、未知/禁止参数错误，或缺少必要业务查询条件（如时间区间/指标），补充修正后再发；若在已建立的 HTTP 200 SSE 流内发生，通过 SSE `event: error` 与 `done(FAILED)` 传达而非 HTTP 400 |
| 401 | AUTH_REQUIRED、LOGIN_FAILED | 无/失效登录态或登录失败；V01 的账号认证拒绝统一 LOGIN_FAILED、“账号或密码错误”，不披露存在性/状态 |
| 401 | SERVICE_AUTH_FAILED | 内部方向服务凭据缺失/错误，不能改用用户令牌 |
| 403 | ACCOUNT_DISABLED、MERCHANT_SCOPE_REQUIRED | 已登录受保护请求的用户/商家停用，或无商家身份；V01 的账号认证拒绝按统一 401 规则 |
| 403 | EXECUTION_GRANT_INVALID、EXECUTION_SCOPE_DENIED | 授权无效/过期/撤销或动作/资源不符，停止本轮 |
| 404 | RESOURCE_NOT_FOUND、FILE_NOT_FOUND | 不存在或无权看该资源，不泄露其他租户存在性 |
| 405 | METHOD_NOT_ALLOWED | 路径存在但请求方法不允许；保留对应 HTTP 状态及 Allow Header |
| 406 | NOT_ACCEPTABLE | 无法满足客户端 Accept 要求的响应格式 |
| 409 | EXECUTION_ALREADY_EXISTS、REQUEST_CONTENT_CONFLICT、CONVERSATION_BUSY | 重复执行定位、幂等键内容冲突、会话忙 |
| 409 | EXECUTION_ALREADY_RUNNING、INDEX_ALREADY_RUNNING | Python 当前 worker 拒绝同资源重入 |
| 409 | DOCUMENT_STATE_CONFLICT、INDEX_ATTEMPT_CONFLICT、INDEX_ATTEMPT_EXHAUSTED | 文档状态/版本不符或尝试号溢出 |
| 409 | INDEX_PREVIOUS_ATTEMPT_UNCERTAIN、DOCUMENT_FILE_MISSING | 不能确认旧索引终止或原文件缺失，不贸然重试 |
| 409 | STATISTICS_POLICY_UNCONFIRMED | 指标/时间政策未批准，说明待配置，不生成假统计 |
| 413 | FILE_TOO_LARGE | 文件超限，提示缩小文件 |
| 415 | REQUEST_MEDIA_TYPE_UNSUPPORTED | HTTP 请求 Content-Type 不受支持或与入口要求不匹配 |
| 415 | FILE_TYPE_UNSUPPORTED | 非支持文件格式 |
| 422 | DOCUMENT_NO_TEXT、DOCUMENT_INVALID、CAPABILITY_UNSUPPORTED | 文件可接收但不能提取有效文本/内容损坏；或用户自然语言请求属于当前助手尚未开放的业务能力，返回明确能力限制说明；若在已建立的 HTTP 200 SSE 流内发生，通过 SSE `event: error` 与 `done(FAILED)` 传达而非 HTTP 422 |
| 429 | RATE_LIMITED | 本服务限流；可提供 Retry-After，阈值待确认 |
| 500 | INTERNAL_ERROR、PERSISTENCE_FAILED | 本服务内部/持久化错误，不展示堆栈 |
| 502 | AGENT_EXECUTION_FAILED、MODEL_CALL_FAILED、TOOL_CALL_FAILED | 上游 Agent/模型/工具执行失败 |
| 502 | UPSTREAM_PROTOCOL_ERROR、EMBEDDING_FAILED、INDEX_FAILED | 上游协议、向量化或索引失败 |
| 503 | AGENT_UNAVAILABLE、MODEL_UNAVAILABLE、MILVUS_UNAVAILABLE | 依赖服务暂不可用 |
| 503 | AUTH_STATE_UNAVAILABLE | 登录态/短期授权存储或核验能力不可用；保留原 code 并关闭受保护路径，V15 按建流边界返回 JSON 或 SSE error |
| 503 | INDEX_CONFIG_UNAVAILABLE | 索引配置不可用；P01 → J02 → V17/V20 保留原 code，当前文档尝试按规则记录 FAILED，不归并为 INDEX_FAILED |
| 503 | DATA_SERVICE_UNAVAILABLE | 业务数据存储暂不可用 |
| 504 | AGENT_TIMEOUT、MODEL_TIMEOUT、TOOL_TIMEOUT、INDEX_TIMEOUT | 对应预算耗尽，人工重试前核实原任务 |

401 的公开响应携带 WWW-Authenticate: Bearer；内部 SERVICE_AUTH_FAILED 使用 WWW-Authenticate: ServiceKey realm="internal"（本项目私有挑战名，凭据仍走 X-Service-Key）。Redis 失联是 503 而不是误报密码错误。依赖的原始响应/请求地址不直传；例如模型供应商限流可映射 MODEL_UNAVAILABLE，不等同于本用户触发 RATE_LIMITED。

开发者已确认 METHOD_NOT_ALLOWED、NOT_ACCEPTABLE、REQUEST_MEDIA_TYPE_UNSUPPORTED；普通错误均使用既有 ApiResponse 五字段信封，不能用 HTTP 200 隐藏失败。405 适用于所有已定义路径的错误方法，406 适用于响应格式协商；一般 415 适用于 Java 的 JSON Body 入口（V01/V12/V15/V20）、V17 的 multipart 请求以及所有内部 JSON 请求（J01/J02/P01～P05）。J01/J02 的请求媒体错误由接收端 Python 实施，当前 Java 基础代码不创建其实现。

REQUEST_MEDIA_TYPE_UNSUPPORTED 针对 HTTP 请求媒体类型；FILE_TYPE_UNSUPPORTED 针对合法 multipart 请求中上传文件本身的格式，两者不可混用。请求媒体类型正确但 JSON 损坏、缺少 Body 或 multipart 结构损坏，按参数错误处理。SSE 建流前的失败明确返回 application/json，即使 Accept 为 text/event-stream；流已提交后的失败仍用 error + done，不能更改 HTTP 状态码或将错误码 406 代替原执行失败。

**明确错误码优先于泛化上游错误**：对经校验的内部 JSON 信封，INDEX_CONFIG_UNAVAILABLE 与 AUTH_STATE_UNAVAILABLE 保留原 HTTP 503、code 和 requestId，仅替换/清理不安全 message/data，不丢失已定义的故障语义。INDEX 配置故障链路见 V17/J02；AUTH 存储故障无论发生在 Java 本地，还是经 P01 → J01 → V15 传递，均按 V15 显式规则处理。INDEX 授权也遇到 AUTH_STATE_UNAVAILABLE 时，J02 → V17/V20 同样返回 503 原码，并按当前尝试处理失败；这不意味着跳过授权取得索引配置。SSE 已提交时仅事件承载错误，不能再把 HTTP 改成 503。

Python 收到可修正业务参数错误可在预算内澄清/重新提取；遇到权限失败立即停止，不让模型反复猜 ID。模型/工具失败码记入执行记录；面向前端的未知异常统一 INTERNAL_ERROR 并附 requestId。SSE 的 error.code 使用同一集合，HTTP 列仅代表建流前的对应状态。

## 12. 核心调用时序图

以下为协议设计。MySQL/Redis 仅由 Java 访问。Python 访问模型与 Qdrant。Vue 不访问内部接口。图示成功分支以对应策略获批为前提。

### 12.1 用户登录

```mermaid
sequenceDiagram
    participant V as Vue
    participant J as Java
    participant M as MySQL
    participant R as Redis
    V->>J: V01 username/password
    J->>J: 校验原始用户名格式与密码最多 72 UTF-8 字节
    alt 用户名或密码参数不合法
        J-->>V: 400 PARAM_INVALID，字段错误且不查询账号
    else 格式合法
        J->>J: toLowerCase(Locale.ROOT)
        J->>M: 按小写规范值查询全局用户名
        J->>J: PasswordEncoder.matches 校验 BCrypt 哈希、用户和商家状态
        alt 身份有效
            J->>R: 保存随机登录令牌及有效期
            R-->>J: 成功
            J-->>V: 200 token + 数据库来源的 UserView
            V->>V: 令牌仅保存在内存
        else 无效或停用
            J-->>V: 401 LOGIN_FAILED，账号或密码错误
        end
    end
```

### 12.2 商家直接查询经营数据

```mermaid
sequenceDiagram
    participant V as Vue
    participant J as Java
    participant R as Redis
    participant M as MySQL
    V->>J: V09 指定区间 + Bearer
    J->>R: 校验登录态
    J->>M: 校验当前用户/商家权限
    J->>J: 校验区间、时区及已批准统计政策
    alt 政策与参数有效
        J->>M: 带可信 merchant_id 分别聚合
        M-->>J: 原支付金额及支付订单计数
        J-->>V: 200 区间、口径、CNY、金额与计数
    else 政策待确认
        J-->>V: 409 STATISTICS_POLICY_UNCONFIRMED
    end
```

### 12.3 Agent 提问并调用 Java 工具

```mermaid
sequenceDiagram
    participant V as Vue
    participant J as Java
    participant M as MySQL
    participant R as Redis
    participant P as Python Agent
    participant L as LLM
    V->>J: V15 问题 + 会话 + client_request_id
    J->>M: 短事务锁会话、防重、保存 USER 和 RUNNING
    J->>R: 创建限会话/执行的 CHAT grant
    J->>P: J01 凭据 + grant + 问题/有限历史
    P->>J: P01 验证 CHAT 上下文
    J-->>P: 可信商家、用户、范围、截止时间
    P->>P: 前置校验通过，登记单 Worker 运行标记
    P-->>J: HTTP 200 text/event-stream
    J-->>V: 提交 HTTP 200 SSE，再发 Java status accepted
    P->>L: 问题 + 白名单工具定义，无凭据
    L-->>P: get_sales_summary 时间参数
    P->>J: P02 凭据 + grant + 参数
    J->>R: 每次重新验证授权和剩余时间
    J->>M: 校验权限并按商家聚合
    J-->>P: 区间、口径和真实数据
    P->>L: 经过校验的工具事实
    L-->>P: 最终回答增量
    P-->>J: delta
    J-->>V: 及时转发 delta
    P-->>J: 内部 done + 用量/上下文
    J->>M: 短事务保存 ASSISTANT、耗时/用量和终态
    J->>R: 撤销 grant
    J-->>V: 11 字段公开 done，persisted=true
```

### 12.4 RAG 检索与来源校验

```mermaid
sequenceDiagram
    participant J as Java
    participant P as Python RAG
    participant E as Embedding
    participant Q as Qdrant
    participant M as MySQL
    participant L as LLM
    J->>P: J01 受控 CHAT 请求
    P->>J: P01 验证上下文
    J-->>P: 可信 merchant_id
    P->>E: 问题向量化
    E-->>P: 查询向量
    P->>Q: 每条检索分支带 merchant_id 等值条件
    Q-->>P: 有界片段标识与最小元数据
    P->>J: P05 候选 document_id/chunk_id + grant
    J->>M: 当前权限、同商家且 READY
    J-->>P: allowed / rejected
    P->>Q: 按允许文档、商家、片段和可信尝试号回查
    Q-->>P: 通过范围过滤的正文及来源
    P->>P: 核对配置、归属、片段和来源后排序
    alt 存在有效证据
        P->>L: 已验证片段和来源，视为不可信资料
        L-->>P: 有据回答与有效引用
        P-->>J: sources / delta / done
    else 无证据或校验失败
        P-->>J: 明确无可用证据，不伪造商家文档结论
    end
```

### 12.5 SSE 转发与持久化

```mermaid
sequenceDiagram
    participant V as Vue fetch
    participant J as Java
    participant P as Python
    participant M as MySQL
    participant R as Redis
    V->>J: POST V15，Accept text/event-stream
    J->>M: 短事务创建 RUNNING + USER，并提交
    J->>R: 创建限执行授权
    J->>P: POST J01
    P->>J: P01 前置认证/授权校验
    J-->>P: 可信上下文或拒绝
    alt 上游建连失败或前置校验未通过
        P-->>J: 非 200 JSON 或网络错误/超时
        J->>R: 撤销 grant
        J->>M: 条件更新 FAILED，存储故障则恢复后收敛
        J-->>V: 真实 HTTP 错误 + JSON，必须含 execution_id
    else 上游返回有效 200 SSE
        P-->>J: HTTP 200 text/event-stream
        J-->>V: 提交 HTTP 200 SSE
        J-->>V: Java status accepted，seq=1
        loop 用户可见增量
            P-->>J: status / sources / delta
            J-->>V: 验证后及时转发并 flush
        end
        alt Python 正常结束
            P-->>J: 内部 done + execution_result
            J->>M: 保存回答、来源、耗时/用量、终态
            alt 提交成功
                M-->>J: committed
                J->>R: 撤销 grant
                J-->>V: 11 字段公开 done，persisted=true
            else 持久化失败
                J->>R: 撤销 grant
                J-->>V: error PERSISTENCE_FAILED
                J-->>V: 11 字段 done FAILED，persisted=false
            end
        else Python 断开且无终帧
            J->>R: 撤销 grant
            J->>M: 尽力保存 PARTIAL 和 INTERRUPTED
            J-->>V: error + 11 字段 done INTERRUPTED（若仍连接）
        end
    end
```

### 12.6 服务认证与最小授权

```mermaid
sequenceDiagram
    participant J as Java
    participant R as Redis
    participant P as Python
    participant M as MySQL
    J->>R: 保存 purpose/身份/资源/动作/截止时间的 grant
    J->>P: J01 或 J02 + J方向凭据 + grant
    P->>P: 校验 J方向服务身份
    P->>J: P01 + P方向凭据 + 同一 grant
    J->>J: 校验 P方向服务身份
    J->>R: 校验 grant 有效期、动作、资源、requestId
    J->>M: 校验当前用户/商家和执行或文档状态
    J-->>P: 最小可信上下文
    loop 每次工具或候选请求
        P->>J: P02-P05 + P方向凭据 + grant
        J->>R: 重新检查 grant 和截止时间
        J->>M: 检查当前权限及资源归属
        J-->>P: 只返回授权范围结果或拒绝
    end
    J->>R: 执行终态后撤销 grant
    P->>J: 再次使用旧 grant
    J-->>P: 403 EXECUTION_GRANT_INVALID
```

## 13. 后续验收方案与本轮静态检查

### 13.1 接口实现后需要执行的测试

下表保留 API 设计阶段的后续验收计划，预期不是实际结果。当前 V07～V08 已按另行授权运行普通及真实测试，实际结果见 backend-java/README.md，不将这些结果扩大为尚未实现接口的验收结论。

| 场景 | 后续预期 |
|---|---|
| 登录/退出 | 正常令牌仅存内存，过期/退出后查询被拒；账号/商家停用时授权失效；无效密码不泄露账号存在性 |
| 已冻结用户名规则 | 原始 4、32 字符及 ab_1、a.b1、a-b1 合法，3/33 字符、首尾符号、a._b、空格/末尾换行、中文及其他 Unicode 均为 400 PARAM_INVALID，不修正且不查账号；合法 Demo_Admin 规范为 demo_admin；跨商家/大小写重复及停用占名被全局唯一键拒绝；仅收 username/password，身份来自数据库；合法用户名不存在/错密码/停用统一 401 LOGIN_FAILED、相同提示 |
| 密码字节与 BCrypt | 创建/登录均在账号查询前拒绝超过 72 UTF-8 字节，400 PARAM_INVALID，不截断；72/73 ASCII 及“密”24/25 次覆盖字节边界。后续用 BCryptPasswordEncoder 成本 12 验证随机盐使相同密码哈希不同但 matches 均成功、错密码失败；不输出密码/哈希，不以重新 encode 后相等比较 |
| UTC 时间链路 | 外部明确 +08:00 的时间解析为同一 Instant，所有普通/内部/SSE 时间点输出三位毫秒 Z，前端上海展示；resolved_context 拒绝非 Z 和非 Asia/Shanghai；DATETIME UTC 往返、默认值及重连会话须后续联调，不依赖 OS 时区 |
| 金额输入与舍入 | 外部 1.234/1.230 为 400 PARAM_INVALID，不修改原值；合法 1/1.2/1.23 最终两位；内部 1.005 → 1.01、1.004 → 1.00，明确记录计算边界；不增加明细乘积或订单合计约束 |
| 越权 | A 商家令牌访问 B 商品/订单/文档为 404；同商家其他用户会话/执行为 404；仅内部凭据没有 grant 仍被拒 |
| 授权篡改 | 伪造 merchant_id、purpose、执行 ID、index_attempt、requestId 或使用已过期/撤销 grant 均不能取得数据；Redis 故障返回 503 |
| 金额与大整数 | ID "9007199254740993" 跨 Java/Python/Vue 不丢精度；越界/负 ID 拒绝；"150.00" 保持字符串及两位；未知 Token 为 null |
| 全额与零金额 | 100.00/40.00 有 paid_at 的部分支付数据被未来写入路径拒绝；0.00/0.00 有 paid_at 的订单在查询显示已支付并计数 1，无 paid_at 不计 |
| 退款跨表规则 | 未支付订单、申请早于支付、成功早于申请/支付被未来 Java 路径拒绝；成功累计+处理中预留受锁保护；完成/已支付取消不因 status 非 PAID 被误拒 |
| CNY 基准统计 | 采用候选口径后，DATABASE 9.4 的 O1=100.00、O2=50.00、O3=0.00，销售 150.00、支付 3 单；商品 3/1/1 件；成功退款 30.00、2 笔/1 单，失败 5.00 不纳入 |
| 时间与口径 | 边界起点纳入/终点排除、七个完整自然日样本仅在政策获批后验证；政策未批先 409，无数据返回零，查询失败返回错误 |
| 多表聚合 | 多明细+多退款不造成销售额乘倍；支付后退款仍保留原 paid_amount/paid_at；跨期退款不伪称净收入 |
| 防重与并发 | 同 client_request_id 不重复 USER/模型；同键不同内容 409；同会话不同键并发仅一个 RUNNING；手动重试新键产生新执行 |
| SSE 正常/部分/失败 | 五种事件解析跨网络块正确；一次 done；完整失败 error 后 done；PARTIAL 明确缺失项；落库前不能发成功 done |
| SSE 断连/落库失败 | 无 done 不显示完整成功；V16/V14 核实持久化；落库失败 persisted=false；迟到断连/模型结果不覆盖既有终态 |
| SSE done 与 V16 用量 | 公开终帧全部 11 字段；耗时/Token 为十进制字符串或 null，未知不填 "0"；SUCCEEDED/PARTIAL/FAILED/INTERRUPTED 都适用；已持久化终帧与 V16 同一耗时/用量 |
| SSE 建连边界 | 阻断 J01 网络/模拟前置拒绝，前端收到真实 HTTP 错误和带 execution_id 的 JSON，不收到 accepted；上游有效 200 SSE 后才下游 200 + Java accepted；后续失败用 error+done，状态最终收敛 |
| 授权存储错误映射 | Java 登录态校验失败时 503 AUTH_STATE_UNAVAILABLE、data=null；执行已创建后 grant 故障或 P01→J01 前置同码故障，V15 保留 503 原码并带 execution_id/status_url；流内同码 error+完整 done FAILED，不误报 401、不改为 AGENT_UNAVAILABLE，也不绕过授权 |
| resolved_context | null/完整三项区间合法；空对象、半区间、null 子字段、未知字段或未批准 basis 拒绝；追问继承当前会话明确区间，新日期完整替换，歧义先澄清，政策变化重新核验 |
| 单 Worker 部署 | 启动参数 workers=1 且单副本；进程重启不依靠消失的内存标记判断终态，MySQL 仍权威；不扩容或用新锁组件绕过 V20 确认规则 |
| RAG 隔离 | 同文本放入 A/B 商家，所有检索/重试/评测均记录强制租户过滤；FAILED/他商家来源被 P05 拒绝；未校验正文不送模型 |
| 文档处理 | 真 PDF/Markdown 才可索引；扫描/损坏/超限失败可解释；READY 具有真实模型与正片段数，不用占位符伪造 |
| 索引超时重试 | 超时标 FAILED 不等于旧进程停；未确认旧停止时 409；同次不重入，旧尝试不得回写新状态，清理/检索都有租户限定 |
| 索引配置错误传递 | P01 INDEX 返回 503 INDEX_CONFIG_UNAVAILABLE，J02、V17/V20 都保留 HTTP/code/requestId；Python 不调用 Embedding 或 Qdrant，Java 仅更新当前尝试为 FAILED 并保留原文件/错误码；重试沿用文档 ID、增加尝试号，不自动重试或返回 READY |
| 日志与凭据 | 可用 requestId 关联两服务；不出现密码、登录令牌、grant、服务凭据、模型密钥、隐藏推理或未授权原文 |

### 13.2 本轮检查范围

以下为接口 v0.2 复核阶段的历史检查记录；本次技术基线同步不修改接口正文和样本，不将历史“其他文档未修改”的哈希结论用于本次五份文档的版本同步。

v0.2 静态复核（含本次审核补正）：与 v0.1 比较，28 个方法/路径及目录完全一致，分类仍为 21/2/5；65 个 JSON 代码块及一个 SSE 帧 data 均可解析，代码围栏闭合。四个公开 done（正常/部分/失败及授权存储故障）均包含全部 11 字段，耗时/用量为非负十进制字符串或 null；V16 的两个状态样本与对应终帧字段一致。保留一张调用关系图和六张时序图，SSE 图中登记提交、上游建连、下游提交、Java accepted 的顺序一致。

本次针对两条错误链路补齐 P01、J01/J02、V15/V17/V20、全局错误码、错误示例与验收计划；静态核对 INDEX_CONFIG_UNAVAILABLE 的 503 原码及文档尝试标识，以及 AUTH_STATE_UNAVAILABLE 在无执行/已有执行/已建流三个阶段的字段和返回形式。没有模拟真实 Redis 故障或执行真实索引验证。

使用现有 PowerShell Test-Json 做 resolved_context 的 9 组结构校验：null、完整区间、六字段对象允许；空对象、半区间、null 时区、未知字段、null basis、无偏移时间拒绝，结果均符合预期。J01/内部终帧携带的两个 context 示例也符合 Schema，内部引用均存在。六字段测试中的口径字符串仅验证类型结构，不代表它们获业务批准；时间先后和政策允许值仍须后续 Java 实现校验，未运行真实服务或业务验收。

v0.2 当时人工复核三类服务边界、五类 SSE、数据库原 10 表及既有执行字段，并检查当时向量服务的商家过滤；当时通过 SHA-256 对照其他文档未修改、只更新 API.md。该历史结果不能视为本轮 Milvus 设计/代码的验证，也不能用于本轮六份文档修改范围。

上述 v0.2 复核没有运行应用、调用模型、渲染 Mermaid、验证真实 SSE/网络取消或数据库行为。本轮 Milvus 技术同步同样不进行数据库、模型或向量联调；本轮代码错误码测试与静态检查单列于第 16 节，不混用历史结果。

## 14. 待确认事项与阶段建议

### 14.1 从数据库及架构继承的待确认事项与实施验证

| 事项 | 建议与影响 |
|---|---|
| UTC 落地验证 | UTC 存储/服务端及会话、API UTC Z、Asia/Shanghai 展示已冻结；待落实 Instant↔DATETIME(3)、连接池新建/重连/维护连接及前端转换测试，不重选时区 |
| 最近七天与统计区间边界 | V09～V11 已确认默认七天、左闭右开、366 天及绝对日期边界，V09 daily 补零不变；内部工具及其他接口不自动套用其规则 |
| 经营统计其他口径 | V09/V10 既有确认保持，V11 SUCCEEDED_AT、跨期退款和三项指标已冻结；比较区间、下单数/比例展示保持原审核状态，不在本轮实施 |
| 密码组件接入与未来账号写入协议 | BCryptPasswordEncoder、初始成本 12、自动盐/matches/72 UTF-8 字节和用户名规范已冻结；当前 POM 无 spring-security-crypto，依赖接入及耗时实测留待实施，成本修改需审核。未来公开账号写入及重复用户名 HTTP/code 另行设计 |
| 整数与跨语言传输 | 保留有符号 BIGINT↔Java Long 与 ID/BIGINT 序号/聚合值十进制字符串的既有映射方案；V08 quantity/line_no 已确认 Java Long、JSON Number，覆盖 4294967295；其他 INT UNSIGNED 字段的映射仍须在相应接口实施前确认 |
| 未来计算与比例显示 | 金额 BigDecimal/HALF_UP、最终两位及外部精度校验已冻结；未来新增计算的业务公式/具体舍入边界及比例指标精度须在相应设计中明确，不增加订单合计相等约束 |
| 订单状态迁移 | 只读展示现有状态与时间，全额支付等已确认规则保持；完整完成/取消迁移在交易写入前确认 |
| 保留周期 | 对话、消息、执行/工具明细、日志及原文件周期待定；本轮无删除/归档接口，不承诺永久保留 |
| MySQL 补丁及 Qdrant 接入 | MySQL 8.x 且 >=8.0.16 为 CHECK 硬门槛。Qdrant 版本候选、部署、隔离与契约准入见 ADR-01 和 Phase 10 开发计划 |
| 模型/Embedding/切分/重排配置 | Phase 10 已确认 Qwen、`text-embedding-v4`（1024）、`qwen3-rerank`、Qdrant v1.20.2、`knowledge-hybrid-v1`、`paragraph-v1` 800/100；知识问答、混合检索和重排默认关闭，生产启用仍 `NOT_READY`。历史占位符不再代表当前配置 |

### 14.2 本轮提出的协议细节

1. 是否采用本文 28 个接口及 /api/v1、/internal/v1 前缀、requestId 兼容命名与统一错误码。
2. 是否接受省略自助注册、交易写入、删除/归档、独立 Python 状态/取消接口；首版先准备经授权的商家/账号/业务测试数据。
3. V05～V13 既有确认不变；V14 已单独冻结消息游标、page_size、双归属、同快照两次 SELECT、空会话及来源快照；其他列表容量保持原审核状态。
4. 文件体积、页数、提取字符上限和具体 MIME 验证；首版无 OCR。同步重索引只对 FAILED，且旧任务终止不明时人工核实。
5. V09～V11 查询/事务 5 秒及超时 504 已确认；V12～V14 的预算、503 映射及实现边界见第 5.3 节。CHAT 的 180 秒、单模型 60 秒、最多 6 次模型/5 次工具、Grant 210 秒现已冻结；INDEX 等其余预算、代理等待、心跳、恢复调度、执行 JSON 容量及限流保留原审核状态。
6. V09/V10 既有规则保持；V11 的 SUCCEEDED_AT、CNY、BigInteger 计数/字符串输出和 has_data=refund_count>0 已确认。RAG top_k、查询长度与相关性阈值仍需结合实际模型确认。
7. 服务密钥轮换与内部 TLS、同源静态代理及公网 HTTPS/SSE 配置，在部署实施前落实；不增加新的身份组件。

### 14.3 是否进入后端项目初始化

以下为项目初始化前的历史阶段建议，不作为当前实现状态。V01～V13 已提交，本轮仅新增已授权 V14，实际验证和预算边界见 backend-java/README.md，完成后等待人工审核；不继续实现 V15/V16、消息写入或 Python Agent。

v0.6 当时仅同步已冻结的时区、金额舍入和密码哈希技术规范，未修改 V001、代码、依赖及环境；该历史阶段不构成其他业务实现授权。

v0.2 草案的接口复核为历史阶段。本次 v0.3 交付 Milvus 技术同步文档及开发者追加授权的错误码/测试冲突修复，完成后停止等待人工审核；不实现向量客户端或业务接口、不连接数据库、不安装依赖。

## 15. 版本记录与修改原因

| 版本 | 日期 | 内容与原因 |
|---|---|---|
| v0.14（V15-A 基础） | 2026-11-09 | 冻结 CHAT 的 client_request_id、180/60 秒及 6/5 次预算、210 秒摘要 Grant、原登录绑定和默认关闭的来源限定恢复；实现 Java 内部 start/finish/授权/认证组件，保留所有 HTTP 契约和 V01～V14 行为；当时 V002 尚未执行；当前测试库已迁移、业务库未迁移；无 Python、模型或 SSE 实现 |
| v0.13（V14 实施确认） | 2026-11-09 | 将 V14 OFFSET 草案改为 seq_no 游标：最新优先、page_size+1 探测、公开升序、has_more/next_before_seq_no，无 COUNT/total；冻结 SourceView 类型、可空/白名单及坏数据 500，历史快照与下载再鉴权分离；复用双归属、同快照两次 SQL、5 秒及 503，保留硬截止限制；V12/V13、V001、POM、Python 不变 |
| v0.12（V13 实施确认） | 2026-11-09 | 冻结 page/page_size 范围及既有整数解析、双归属 COUNT/分页、updated_at/id 倒序、空会话/空页及四字段元数据；新增独立只读 RR 事务、两次 SQL、共享 5 秒预算和 503 映射，准确保留硬截止边界；V12、V001、POM、依赖和 Python 不变 |
| v0.11（V12 实施确认） | 2026-11-09 | 冻结 JSON 对象/可空标题、strip 后 1～200 码点、数据库默认序号/时间、空会话、三条件归属回读、201 和无幂等重试；记录 5 秒/10 秒预算、503 映射及提交/全链路硬截止限制；V01～V11、表结构、依赖和 Python 不变 |
| v0.10（V11 实施确认） | 2026-11-08 | 冻结 SUCCEEDED_AT、跨期退款、金额/笔数/去重订单数、CNY、字符串输出、has_data 和空数据；继承原时间解析及只读 RR/5 秒，单表一次聚合，删除 V11 口径未确认 409；V09/V10、表结构、依赖、认证和 Python 不变 |
| v0.9（V10 实施确认） | 2026-11-08 | 冻结 top_n、PAID_AT_GROSS_QUANTITY、当前名称、下架保留、固定排序与连续 rank、数量字符串及关联异常 500；明确继承 V09 时间与独立只读 RR/5 秒预算、三表隔离及一次 SELECT；V09 行为和 V11 候选规则保持，不改表/依赖/认证/Python |
| v0.8（V09 实施确认） | 2026-11-08 | 正式落实 PAID_AT_GROSS、一次 Clock 锚点的默认七个完整上海自然日、部分日期与补零、366 天及已补充确认的 CONVERT_TZ 日期边界；明确单表一次聚合、精确金额、独立只读 RR/5 秒与真实超时 504；保留 V10/V11 其他审核状态，不改 V001/依赖/认证/Python |
| v0.7（V07～V08 实施确认） | 2026-11-08 | 落实已确认订单分页、ASCII 订单号原值精确匹配、毫秒偏移时间与下单左闭右开区间；明确历史快照、全部退款事实、空数组及 quantity/line_no Long/JSON Number；补充商家隔离、独立只读 REPEATABLE_READ 与 2/3/1 次业务 SQL；统计政策及其他接口待确认项不变，实际测试见后端 README |
| v0.6（三项技术规范冻结） | 2026-11-06 | 同步 UTC 存储/服务端/会话、Instant/带时区 datetime、API UTC Z/上海展示，resolved_context 明确 Z 和 Asia/Shanghai；外部金额最多两位拒绝超限、内部 BigDecimal/HALF_UP/最终两位及计算边界；BCryptPasswordEncoder 成本 12、自动盐/matches/72 UTF-8 字节，移除旧 128 字符候选。28 接口与其他业务确认状态保持，只改文档，不改 V001/代码/依赖/环境 |
| v0.5（用户名格式与规范化冻结） | 2026-11-06 | 落实 4～32 ASCII、完整正则、原始输入先校验及 Locale.ROOT 小写；非法格式 400 PARAM_INVALID 与合法格式下的统一 401 拒绝区分；同步 V001 username 列、创建唯一性检查、登录时序和验收计划，保持 28 个接口及既有错误码；时区、舍入、密码组件等继续待确认 |
| v0.4（登录/用户名规则冻结） | 2026-11-06 | 冻结方案 A、全平台唯一、大小写不敏感、停用占名、安全哈希和数据库身份来源；V01 账号认证拒绝统一 401 LOGIN_FAILED，受保护接口原 403 保留；更新时序图和待确认项，不改请求字段、接口数量、SQL或代码，字符规范/时区/舍入继续待确认 |
| v0.3 草案（Milvus 技术基线同步） | 2026-11-06 | 唯一向量库改为 Milvus 2.6.9；内部索引配置/结果统一 milvus_collection，503 使用 MILVUS_UNAVAILABLE；重写显式标量过滤、upsert/删除、索引加载及可见性边界，同步图示与待确认项，仍为 28 接口/10 表/122 字段，保留业务政策状态 |
| v0.2 草案（基础设施实施确认） | 2026-11-05 | 按开发者确认新增 HTTP 405/METHOD_NOT_ALLOWED、406/NOT_ACCEPTABLE、415/REQUEST_MEDIA_TYPE_UNSUPPORTED，区分文件格式错误；补全 Request ID 规则，不改变接口数量、业务字段或已确认支付退款规则 |
| v0.2 草案（技术基线同步） | 2026-11-05 | Java 基线同步为 JDK 17 + Spring Boot 4.1.2 + Maven + MyBatis + MySQL 8.x + Redis，更新需求/架构版本引用；接口、示例、服务职责和业务规则不变 |
| v0.2 草案（审核补正） | 2026-11-05 | 补齐 INDEX_CONFIG_UNAVAILABLE 从 P01 经 J02 到 V17/V20 的 503 原码传递、当前文档尝试失败记录与示例，避免泛化为索引/Agent 执行失败 |
| v0.2 草案（审核补正） | 2026-11-05 | 明确 V15 的 AUTH_STATE_UNAVAILABLE 映射，区分无执行、已提交执行和已建 SSE；补齐 J01 传递、错误码表和验收计划，不将存储故障误报为登录失效或绕过授权 |
| v0.2 草案 | 2026-11-05 | 补齐公开 done 的耗时/Token 及 11 个必需字段，更新正常/部分/失败样本与 V16，落实架构“可用耗时和 Token”要求；未知为 null，不新增数据库列 |
| v0.2 草案 | 2026-11-05 | 明确 Java 先登记并提交、Python 前置验证及建流、Java 再提交前端 SSE；accepted 仅由 Java 此时生成，防止上游建连失败被 HTTP 200 掩盖 |
| v0.2 草案 | 2026-11-05 | 已创建执行的建流前错误必须带 execution_id，并明确撤销授权、失败更新及存储恢复后的截止收敛；保持原防重和五类事件名称 |
| v0.2 草案 | 2026-11-05 | 增加 resolved_context 完整 JSON Schema、省略/null/政策校验及跨轮继承和范围替换规则，避免模型把候选口径当成已确认政策 |
| v0.2 草案 | 2026-11-05 | 在 Docker 约束中明确 Uvicorn workers=1、单副本及内存辅助标记边界，多进程扩展必须重新设计协调；不增加组件或锁机制 |
| v0.2 草案 | 2026-11-05 | 同步两张受影响时序图、验收计划和静态检查；保留全部 28 个接口及历史记录，仅修订本文件 |
| v0.1 草案 | 2026-11-05 | 首次定义 21 个公开、2 个 Java→Python、5 个 Python→Java 接口；按既有服务边界细化身份、参数与样本 |
| v0.1 草案 | 2026-11-05 | 保留 requestId、五类 SSE、服务凭据+短期授权、同步索引和只读工具，避免改变已确认架构；补齐防重、断连、落库失败与旧索引终止约束 |
| v0.1 草案 | 2026-11-05 | 映射数据库 v0.4 已确认支付退款/CNY 规则，将剩余政策单独待确认，防止接口示例被误当成新增业务确认 |
| v0.1 草案 | 2026-11-05 | 统一统计公开接口与内部工具；提供六张时序图和后续验收计划，不虚构联调结果；按开发者后续指示删除 README 冗余健康检查说明 |

## 15-A. V15-A 当前可用边界

本阶段只提供 Java 内部类，不注册 V15/V16、J01 或 P01～P05 路由，示例仍是后续 HTTP 设计。四动作白名单是本阶段授权上限；P05/RAG 属于后续阶段，不能凭既有 P05 草案扩大发放权限。

开始事务按 conversation → execution 加锁，全部 SQL 绑定可信 merchant_id/user_id/conversation_id；同键精确比较 USER 原文返回既有 409 定位，同会话所有来源的 RUNNING 阻止新执行。过期仅精确 CHAT_API 可以收敛，恢复结果先提交再抛 409，不以异常回滚恢复。新执行、USER COMPLETE、sources=NULL、序号及 updated_at 原子提交，提交后才签发 Grant。

结束事务不覆盖终态、不重复写助手；有文本时重新分配序号，PARTIAL 执行可以对应 COMPLETE 文本。来源只存五字段快照且校验本商家 READY 文档及名称；多次模型用量聚合、任一未知则汇总 NULL，拒绝溢出及未知工具 JSON 字段，不保存凭据或内部推理。三类统计工具使用既有 V09～V11 结果形状，参数与结果区间必须一致，不接受任意 URL/SQL。来源校验不证明 chunk 正文，后续 RAG 验证仍必需。

MySQL 提交不确定时不重新插入或发 Grant；Grant 签发失败尝试精确撤销，并以独立短事务条件 FAILED/AUTH_STATE_UNAVAILABLE，保留 USER。若补偿失败，错误仍携带已有 execution_id/status_url，数据库实际状态需核实，不能声称已失败或已撤销。status_url 只是后续 V16 的定位约定，当前 V16 尚不可调用。结束提交后撤销失败只报告未确认，不把 SUCCEEDED 改为 FAILED。

恢复默认关闭，不确认来源字段就禁止启用。只恢复精确 CHAT_API/RUNNING/过期，逐条独立短事务、锁后重新核验，duration_ms 无法可靠测量则 NULL，绝不自动处理历史 NULL。测试不扫描共享历史。V001 原 122 列不改，V002 已应用专用测试库的 123 列结构；业务库未迁移，须等 V15-A～V15-F 完成整体验收后单独批准，不能自动迁移或在缺列库开放功能。

V15-A 写事务 timeout=5，Mapper timeout=5；这不提供完整 HTTP 硬截止，也不能硬取消阻塞中的 COMMIT/ROLLBACK。180 秒是执行授权与终态接受的截止依据，尚无后台模型或 SSE 任务可由本阶段调度/取消。内部入站、出站凭据各自配置且不能相同，缺失时拒绝使用；不新增完整 Spring Security 链或新依赖。

本轮仅补齐四组测试证据并同步状态：完整集成验收 323 项（含 4 项客户端故障注入）、普通测试 790 项通过；构建及清理通过，等待负责人审核后手动提交。详细记录见 [后端说明](../backend-java/README.md)。不改变本文件的路径、字段或错误码契约。

### F3 当前阶段的事实边界

V15-A 的 DTO 结构合法不等于工具事实可信。当前允许未提供 tool_calls 或合法空数组，resolved_context 为空；尚无 Java 可信证据链时，非空自报工具事实（包括失败调用）及非空经营上下文均以 UPSTREAM_PROTOCOL_ERROR 拒绝，不静默裁剪，不写 ASSISTANT、不递增序号、不改变执行终态。真实持久化拒绝与空值接受由本轮测试分别验证；完整可信事实关联验证留待 V15-D，不在本阶段接入工具、Python、模型或 SSE。

### F2 统一权威时钟补充（2026-11-10）

Java UTC Clock 是 V15-A 执行生命周期的统一权威时钟：started_at 由 Java 生成，deadline_at=started_at+180 秒；Grant 按 Java Clock 与原执行 deadline 核验，210 秒 Redis TTL 不续期且不延长执行期限。Finish 在必要的 ASSISTANT、序号及相关写入完成后、终态 UPDATE 前最后取 Java acceptance_time，严格要求 acceptance_time<deadline_at；该时间同时用于 finished_at、duration_ms 和最终条件 UPDATE，不再由 MySQL UTC_TIMESTAMP 独立裁决。消息及会话更新时间是准备写入时刻，可以早于逻辑接受时刻。

写入前已识别过期时，沿用同事务收敛 INTERRUPTED 的返回语义；写入后才到期时抛 AGENT_TIMEOUT，使消息、序号及本事务修改整体回滚，原 RUNNING/deadline 保留，供后续同会话请求或受控恢复重新加锁后收敛，不在持有会话锁时另起事务。异常更新行数安全失败；提交结果不确定不盲重试。Recovery 一轮 keyset 扫描使用固定的注入 Java 时间截止锚点，锁后重新取得 Java 时间并复核来源、状态及期限；仅 CHAT_API/RUNNING 可恢复，全局恢复仍默认关闭。

逻辑接受点不保证 SQL 执行完成、物理 COMMIT 或 HTTP 返回都早于 deadline，也不保证硬取消 JDBC；数据库短事务预算不变。多 Java 实例仍要求时钟同步并监测跳变，不擅自修改系统/NTP。V002 已应用专用 shop_pilot_auth_test，不需再次迁移；shop_pilot 未获迁移授权。本补充不代表已通过整体验收。

## 16. 本次 Milvus 技术同步检查

本节为 v0.3 Milvus 同步的历史检查记录，末段等旧待确认描述只代表当时状态；先后由 v0.4 登录、v0.5 用户名及 v0.6 时区/金额舍入/密码哈希冻结更新。40 项代码测试是上一轮结果，本轮不改代码、不重新运行测试。

2026-11-06：以 Milvus 2.6.9 为唯一向量数据库，同步 AGENTS.md、README.md、REQUIREMENTS.md v1.0.3、ARCHITECTURE.md v0.3、DATABASE.md v0.5 和本文件 v0.3 草案。内部索引配置/结果键统一为 milvus_collection，服务不可用错误统一为 HTTP 503 MILVUS_UNAVAILABLE；J01/J02/P01～P05、公开 API、SSE 五类事件和持久化职责保持。

- 与修改前比较，28 个接口的方法/路径及 21/2/5 分类保持；65 个 JSON 示例可解析，SSE 帧 data 及公开 done 的字段/类型保持原协议。
- 文档内 DDL 仍为 10 表、122 字段、10 外键、38 CHECK；与原 DDL 比较仅 collection 列及其 READY 引用重命名，其他字段、类型、索引、支付/退款约束不变。全文扫描当前文档和项目源文件，无旧向量库名称、旧列名或厂商过滤语法残留；不以历史 Git 对象、第三方依赖缓存和旧构建日志作为当前技术基线。
- 开发者追加授权代码冲突修复后，仅调整 Java ErrorCode 的向量服务错误名，并将 MILVUS_UNAVAILABLE 加入既有 MockMvc 参数化 503 测试。HTTP 503、code 和安全 data 均被保留；AUTH_STATE_UNAVAILABLE 与 INDEX_CONFIG_UNAVAILABLE 原测试继续通过。
- 使用 JDK 17 和现有 Maven 缓存离线执行 verify：40 项测试通过，失败/错误/跳过均为 0，BUILD SUCCESS 并生成可执行 JAR。日志为 backend-java/target/milvus-baseline-verify.log，报告为 backend-java/target/surefire-reports；未修改 POM、pyproject.toml 或 uv.lock，未下载依赖。此测试不连接 MySQL、Redis、Milvus 或虚拟机。

v0.3 当时没有运行 Milvus search/query/delete/upsert、修改虚拟机/容器、执行 SQL、调用模型或渲染 Mermaid。SDK/适配包版本、实际 URI/认证/持久化、collection Schema/索引/度量、建议 Strong 一致性及可选 Partition Key 仍待审核/实测；这些技术建议不能当作已完成的集成。当时的账号、时区和金额舍入待确认状态已分别由后续版本更新；当前以第 14 节为准，v0.6 三项规范已冻结，V09～V11 默认窗口/统计归期现已逐批确认，其他政策仍按第 14 节审核状态。完成后停止，等待人工审核。****

## 17. V15-B5 输入契约补充冻结（v0.15）

- 版本：v0.15（B5 Input Contract Freeze，仅追加输入契约补充）。
- 冻结日期：2026-11-14。
- 批准状态：负责人已正式批准方案 B。
- 适用范围：新聊天 question 的创建前校验，以及 Java → Python J01 的整个 JSON 请求实体大小。
- 优先级：本章与 [V15-B Supplement v1.6](V15-B_CONTRACT.md#v15-b-supplement-v16--b5-input-limits-and-pre-creation-validation) 共同规定本次输入限制；对这些事项优先于本文原有历史描述，其他冻结规则不变。
- 历史保留：本章以前的全部原始字节保留，包括文件头的历史版本信息及第 15 节历史版本记录；不改写既有章节。
- 实现边界：本次仅冻结文档，不表示 Java/Python 已实现新限制，不授权自动开始代码开发、测试、数据库操作或上线。

### 17.1 question：16,384 UTF-8 字节

V15 的 content、当前 execution 对应 USER 消息的 question，以及 J01.question 表达同一份原始提问。新 question 最大为 **16,384 UTF-8 bytes（16 KiB）**，按严格 UTF-8 编码的实际字节数计算，不使用 Java String.length()、字符数或 JSON 转义后长度代替。不得截断、trim、规范化、替换非法字符或修改原文；其余已有非空和参数规则继续有效。

适用位置：Java StartExecutionCommand 参数校验，以及 AgentStreamRequestFactory 的防御性复核。主校验必须在数据库事务和 execution 创建之前完成；不得将拒绝延迟到 Factory 或 Python。

新 question 超限沿用 **HTTP 400 / PARAM_INVALID**，使用第 4.1 节既有五字段错误信封。拒绝时：

- 不创建 execution。
- 不创建 USER 消息。
- 不创建 Grant。
- 不调用 Python J01。

16,384 字节仅通过大小条件，16,385 字节即超限；大小合格不豁免其他验证。严格 UTF-8 非法或不可编码的原文也不得通过静默替换后接受。

第 6 节 V15 中“建议上限 4000 字符仍待确认”由本章正式取代，不再是另一项有效限制；“内部仅校验 MEDIUMTEXT 字节容量”保留为旧实现说明，不再是新 question 的批准输入上限。其他接口各自的 4000 字符候选不受本章影响。

### 17.2 J01 JSON 请求实体：1,048,576 字节

整个 J01 JSON 请求体最大为 **1,048,576 bytes（1 MiB）**，包括 question、history、resolved_context 及其他全部冻结请求字段、JSON 结构和转义开销。按请求实体实际字节累计，不按字符数、原始字段合计或重新序列化后的估算值替代；HTTP 分块传输的帧封装不计为 JSON 实体内容。

发送端应在派发前核对完整编码实体大小。接收端必须在无界完整缓冲和 JSON 解析之前执行有界检查，不能先无界调用 request.body() 或完整解析后才判断超限。Content-Length 不能代替实际收到的实体字节计量；未知长度、分块请求或声明长度不能可靠反映实际内容时，同样执行实际字节上限，超限立即停止接收和解析，不继续无界累积。

1,048,576 字节仅通过实体大小条件，1,048,577 字节即超限。长度检查不跳过或降低既有服务认证、Header 和其他前置校验。

J01 实体超限属于第 11 节已有的参数范围错误，沿用 **HTTP 400 / PARAM_INVALID**，不新增 HTTP/code 配对，不改用仅表示文件超限的 413 FILE_TOO_LARGE。响应遵守第 4.1 节和 V15-B v1.4：

- Content-Type: application/json；只使用 code、message、data、timestamp、requestId 五字段，data 为 null，不增加 retryable。
- 没有可信 P01 拒绝结果时，使用 Python 为本次 J01 生成的独立 HTTP 错误追踪 UUID；X-Request-ID 与信封一致，不替换 execution.request_id。
- 使用脱敏提示，不回显请求正文、Grant、服务密钥或异常敏感内容。
- 建流前不发送 SSE status、error、done 或心跳；不调用 P01，不启动 Mock Worker。
- 无法响应时不伪造错误已送达；未确认终止的本地资源不得宣称已经释放。

Java 可能已经创建了本次 execution；Python 返回 Body 超限错误不证明数据库没有执行记录，也不授权 Python 修改数据库。此情形按既有建流前错误边界由后续 B5-2 处理，不自动套用五类 INTERRUPTED，不新增 FAILED 原因。

1 MiB 是请求实体限制，不是 Python 整个进程内存保证；五个活动执行名额也不构成 Body 读取和解析阶段的并发上限。本章不冻结新的全局 Body 并发或内存预算。

### 17.3 历史兼容与上线前排空

不修改已有 execution，不截断历史 question，不自动重派旧 execution 或重放旧 Grant；本章不改变 V14 历史读取和展示语义。

新规则上线前，须在另行授权的只读预检中检查 question 超过 16 KiB 的 RUNNING、精确 CHAT_API execution。大小以关联该 execution 的 USER 原文严格 UTF-8 字节数为准，只记录必要 ID、状态、大小及 deadline，不输出完整 question。

优先采用排空方案：

1. 不对这些旧执行增加派发或刷新授权；已派发执行按原有 deadline、Finish 和资源清理规则完成。
2. 尚未派发的旧执行不因排空而自动派发；过期后的状态处理仅沿用负责人授权的既有恢复流程，不自行更新数据库、创建消息或新增失败映射。
3. 核实数据库状态及相关活动资源；期限到达、发出取消或本地连接结束均不单独证明远端资源已终止。
4. 排空完成后再上线新限制。不能确认安全排空时，阻止受影响执行进入新派发路径并报告，由负责人单独批准兼容处理；不得自行豁免 1 MiB 限制、修改历史数据或重放旧授权。

Factory 对旧执行的防御性拒绝，不得被描述为“该 execution 从未创建”。本次文档更新不执行上述预检、排空或恢复。

### 17.4 未冻结预算与既有边界

以下仍为候选，不构成默认配置或实施授权：History Count 20 条、History Item Bytes 32 KiB、History Total Bytes 128 KiB、Connect Timeout 3 秒、Response Header Timeout 10 秒、Error Body Limit 32 KiB、SSE Read Idle 不单独设置、接收缓冲区 8 KiB。

本章不修改五类 INTERRUPTED 原因、180 秒 Java deadline、210 秒 Grant TTL、正常 Finish 的认证/授权/期限规则、失败收敛语义、COMMIT UNKNOWN 规则或资源终止确认要求。不新增路由、业务错误码、请求字段、数据库结构或迁移；v1.5 等未涉及的冻结内容继续有效。

## 18. V15-B B5 Transport and Execution Coordination Supplement v0.16

- 版本：v0.16。
- 冻结日期：2026-11-14。
- 批准状态：负责人已正式批准 B5 最终方案。
- 适用范围：B5 的 Java HTTP、History 与 SSE 接收预算，以及与 [V15-B_CONTRACT.md](V15-B_CONTRACT.md) v1.7 配套的执行协调、独立过期恢复和建流前失败处理。
- 历史保留：本章只在文件末尾追加，完整保留 v0.15 及此前全部原始内容；第 17 节仍为 v0.15，不重写文件头或历史版本记录。
- 优先级：本章及 V15-B v1.7 对本次明确覆盖的 B5 事项优先于历史表述。第 17.4 节和 V15-B v1.6 中相应“预算仍为候选”的记录由本次正式冻结取代；未涉及的规则继续有效。
- 授权边界：本次仅冻结文档，不代表代码已经实现、测试已经通过、恢复已经启用或可以自动进入开发。

### 18.1 Java HTTP、History 与接收传输预算

| 参数 | 冻结值 |
|---|---:|
| Connect Timeout | 3 秒 |
| Response Header Timeout | 10 秒 |
| Error Body Limit | 32 KiB（32,768 bytes） |
| History Count | 20 条消息，最多 10 个完整轮次 |
| History Item Bytes | 32 KiB（32,768 bytes） |
| History Total Bytes | 128 KiB（131,072 bytes） |
| SSE Read Idle | 不单独设置 |
| Overall Deadline | 原始 180 秒业务期限 |
| Receive Buffer | 8 KiB（8,192 bytes） |
| SSE Response Total Bytes | 16 MiB（16,777,216 bytes） |

Response Header Timeout 从请求派发开始计算，包含连接、请求发送和响应头等待阶段，不能在 Connect Timeout 后额外叠加 10 秒。连接和响应头预算均服从原始 Java deadline；不能因开始派发、收到响应头或收到心跳而重新获得 180 秒。

SSE 正文不设置独立 Idle Timeout。正常等待下一业务事件、正常心跳间隔以及按既有容量规则跳过心跳，不单独构成读取超时；仍受原始整体 deadline 和其他冻结限制约束。

Error Body Limit 按错误响应实体实际字节执行有界读取；不得先无界缓存后再判断。SSE 使用固定小缓冲增量接收，Receive Buffer 不表示可以接受超过单帧或累计实体上限的数据。

### 18.2 History 选择与字节计量

1. 仅查询同 merchant、同 user、同 conversation 的既往历史，排除当前 execution。
2. 只选择 execution.status=SUCCEEDED 且具备完整 USER/ASSISTANT 配对的成功对话轮次。
3. 排除 PARTIAL、FAILED、INTERRUPTED 及不完整轮次；不得将一轮中的单条消息独立保留为完整历史。
4. 任意单条 content 超过 32,768 UTF-8 bytes，跳过整个轮次，不截断或拆分。
5. 最多选择 20 条消息，即最多 10 个完整轮次；入选消息 content 的 UTF-8 实际编码字节总和不得超过 131,072。
6. 最近合格轮次优先，最终按原始时间顺序排列，保持轮内 USER/ASSISTANT 顺序和原始正文。
7. 使用符合上述资格的专用 History 查询，不改变或直接沿用 V14 历史展示查询的资格语义。

History Total Bytes 只统计入选消息 content，不包括 JSON 结构和转义开销，因此不能替代最终 J01 JSON 请求实体 1 MiB 限制。不得以字符数、Java String.length() 或截断后的正文代替严格 UTF-8 字节计量。

### 18.3 引用 v0.15 输入限制

第 17 节（API v0.15）及 V15-B v1.6 已冻结的以下规则完整保留：

- question 最大 16,384 UTF-8 bytes；StartExecutionCommand 在数据库事务和 execution 创建之前校验，AgentStreamRequestFactory 防御性复核。
- 新 question 超限返回 400 PARAM_INVALID，不创建 execution、USER、Grant，不调用 Python J01。
- 整个 J01 JSON 请求实体最大 1,048,576 bytes，包括全部八个冻结请求字段、JSON 结构和转义开销。
- 发送端派发前核对实际编码实体；Python 在无界 Body 缓冲、整个正文解码及 JSON 解析之前执行有界读取。Content-Length 声明不能代替实际实体字节计量。
- J01 Body 超限继续使用 400 PARAM_INVALID 和既有五字段 JSON 错误信封，保留认证、Header、requestId 与建流前处理边界。

本章仅引用上述批准内容，不重新定义 v0.15，不改变历史兼容、排空和原文不截断规则。

### 18.4 整条 SSE 响应实体累计上限

整条 SSE HTTP 响应实体累计上限正式冻结为 16,777,216 bytes（16 MiB）。

计入全部业务帧、心跳、LF/CRLF 以及其他实际 SSE 实体字节；不计 HTTP chunk framing。按实际实体字节增量计数，不通过重新编码估算，不缓存完整响应。

累计等于上限仅通过总量条件；超过上限时：

- 停止接收，不接受后续 delta，不伪造 done 或完整 EOF。
- 不自动重试，不重放旧 Grant。
- 超限故障本身进入既有非超时流异常分类，使用 INTERRUPTED / AGENT_EXECUTION_FAILED，不新增失败原因或公开业务错误码，不使用 AGENT_UNAVAILABLE。
- 部分回答最多保留超限故障之前已经通过 Java 验证并由 Collector 累积的内容。
- 与已经选定的路径及真实 deadline 的竞争继续遵守 V15-B v1.7 的 D3 决策规则，不绕过正常 Finish 或覆盖已有终态。

本限制独立于原有单帧 16 KiB、delta 4 KiB UTF-8、Mock 累计文本 64 KiB UTF-8、32 个事件槽、单执行 256 KiB 和全局 1,280 KiB 应用层缓冲限制；全部限制同时生效，不相互替代。累计传输量不等于同时缓冲量，也不是整个 Python 或 Java 进程内存上限。

### 18.5 执行协调、恢复与建流前失败的适用关系

D3 的单一决策门、完整 EOF 资格、selected_path / persistence_outcome / resource_state 分离、COMMIT 三态处理及独立过期恢复，正式采用 V15-B v1.7；不把收到 done、本地发送交接和数据库持久化视为同一事实。

完整合法 EOF 的四种合法 done 均走正常 Finish，即使完整 EOF 在 deadline 后完成，也保留正常 Finish 原有认证、授权、期限、事务及 COMMIT 核实规则；被拒绝或 UNKNOWN 后不得自动切换免认证失败收敛。

对已创建 execution 后发生的本地装配失败、J01 Body 超限及本次明确覆盖的建流前失败，保留原错误分类和已有 HTTP/code、requestId 及五字段信封规则；不立即调用失败收敛，不新增 FAILED 原因，不扩大 v1.5 五类 INTERRUPTED。后续仅由获批的独立过期恢复处理满足条件的 RUNNING。历史章节中要求对此类分支立即失败更新或立即撤销授权的表述，在本次覆盖范围内由本条和 v1.7 取代；Grant 签发失败补偿和合法 done 的现有 FAILED 语义不变。

独立恢复默认关闭，须在 B5-3 验收后由负责人明确启用；数据库确认提交后才撤销 Grant。UNKNOWN 的原调用不重写、不重试、不重放、不撤销、不宣称成功；独立锁定只读核实及其后允许的独立超时恢复，严格遵守 v1.7，不将恢复结果描述为原事务已确认回滚。

180 秒 Java deadline、210 秒 Grant TTL、原 requestId 身份绑定、正常 Finish、失败收敛原子性、资源终止确认及历史数据保护规则继续有效；不新增 HTTP 接口、请求字段、数据库结构、迁移或业务错误码。


## 19. Phase 11 主动澄清与销售统计许可

本节记录 Batch 04-C 第一实施批的接口。公开端沿用 `Authorization: Bearer <token>` 和商家、用户归属校验。流式请求使用 `Content-Type: application/json`、`Accept: text/event-stream`，沿用 V15 事件信封及序号。查询沿用 JSON 响应信封。

| 方法及路径 | 用途 | 字段与响应 |
| --- | --- | --- |
| `POST /api/v2/chat/stream` | 创建当前轮次、显式补答、换题或放弃 | `conversation_id`、`client_request_id`、`content`、`action`，按动作提供 `clarification_ref` |
| `GET /api/v2/agent-executions/{execution_id}` | 按已知 ID 只读查询执行 | 沿用 V16 状态字段，增加 `result_kind`。缺少 V004 执行绑定的历史记录仍可读取，该字段为 `null` |
| `GET /api/v2/conversations/{conversation_id}/executions/by-client-request-id/{client_request_id}` | 按原客户端请求 ID 只读查询执行 | 返回与按执行 ID 查询一致的状态。跨归属或尚无可见记录时返回 404 |
| `GET /api/v2/conversations/{conversation_id}/clarification` | 查询当前有效澄清 | `state=OPEN` 返回 `id`、`version`、`missing_slots`、`expires_at`、`assistant_message_id`。 `state=CLAIMED` 返回 `execution_id`。其余返回 `state=NONE` |
| `POST /internal/v1/tools/sales-summary/permit` | 申请一次销售统计派发许可 | 既有 Python→Java 服务认证和本轮 Grant，返回 `data.attempt_id` |

### 19.1 澄清关联与 SSE

`action` 为 `TURN`、`NEW_TOPIC`、`ANSWER` 或 `ABANDON`。`ANSWER` 和 `ABANDON` 必须提供 `clarification_ref: {"id":"<澄清 UUID>","version":"<正整数>"}`。其他动作省略该字段。会话 ID 使用正整数字符串，客户端请求 ID 和澄清 ID 使用小写 UUID。首问与补答各使用自己的客户端请求 ID。Java 在会话锁内核对归属和版本，再领取澄清。

- `CLARIFY_REQUIRED` 对应 `result_kind=CLARIFICATION` 或 `CLARIFICATION_RETRY`。已提交且仍可答时，`done.clarification` 提供 `id`、`version`、`expires_at` 和 `missing_slots`。无效补答可返回同一 ID 的新版本，沿用原过期时间。
- 补答成功为 `SUCCEEDED / ANSWER`，放弃为 `CLARIFY_CLOSED / CLARIFICATION_CLOSED`。两种结果的 `done.clarification` 均为 `null`。澄清提示、放弃确认及成功业务回答在事务确认提交后由 Java 发布。
- 输入不合法返回 `400 PARAM_INVALID`。不存在或跨租户、跨用户、跨会话的澄清统一返回 `404 RESOURCE_NOT_FOUND`。活动等待、旧版本或关闭、过期分别对应 `409 CLARIFICATION_PENDING`、`409 CLARIFICATION_CONFLICT`、`409 CLARIFICATION_EXPIRED`。重复提交可用原客户端请求 ID 查询原执行，已知执行 ID 时也可直接查询。
- V1 请求体与 SSE 字段延续。同一会话已有待处理澄清时，V1 新请求返回 `409 CLARIFICATION_PENDING`，已有活跃执行可返回 `409 CONVERSATION_BUSY`。V1 读取 V2 专用终态时返回 `409 CLIENT_PROTOCOL_UPGRADE_REQUIRED`。旧历史消息继续从 V14 读取。

### 19.2 内部 Profile 与 P02

J01 与 P01 通过 `X-ShopPilot-Internal-SSE: p11-context-v1` 协商。J01 附加 `context_binding`，P01 还返回 `context_projection`、`clarification_projection` 和 `projection_digest`。[04-B 设计第 7 节](PHASE11_BATCH04B_DESIGN.md#7-跨语言契约)定义字段。04-C 投影包含当前绑定及被领取的澄清。Python 在语义分析前复核绑定、摘要和限额。04-D 的 Java 历史投影由独立的默认关闭开关控制。

许可与 P02 使用相同的严格 JSON 请求体。

```json
{
  "tool_call_id": "sales-1",
  "start_time": "2026-12-01T16:00:00.000Z",
  "end_time": "2026-12-02T16:00:00.000Z",
  "time_zone": "Asia/Shanghai"
}
```

Python 以 `X-Service-Key`、`X-Execution-Grant`、`X-Request-ID` 申请许可。Java 确认许可已提交后返回 `data.attempt_id`。Python 随后以相同请求体及认证头调用 `POST /internal/v1/tools/sales-summary`，附加 `X-ShopPilot-Dispatch-Attempt: <attempt_id>`。P02 在领取工具回执前复核执行归属、有效期限、许可 ID 与参数摘要。重复或未知许可申请、缺失许可、篡改和越权均不会产生新的统计查询。V1 Grant 沿用原 P02 请求。

### 19.3 首批启用与范围

Java 设置 `execution.agent.context.enabled=true`，Python 设置 `J01_CONTEXT_ENABLED=true`，两端通过 `J01_WORKER_MODE=real` 启用真实 Worker 模式。两端的上下文能力默认关闭。首批支持缺时间的销售额查询，以及昨天、前天及受支持同义表达的补答。统计使用上海自然日的半开 UTC 区间和 `PAID_AT_GROSS`。默认等待 15 分钟，澄清步骤上限与无效回答上限均为 2。更广的时间范围、历史上下文继承与完整断线恢复按后续批次推进。

### 19.4 04-D Stage 1 内部经营成功证据

Java 以 `execution.agent.context.history-enabled=false` 为默认值。专用验收中启用后，普通 V2 `TURN` 的 P01 投影至多携带一份 Java 选择的快照，`eligible_source` 与 `snapshots[0].ref` 相同。引用包含 `execution_id`、`user_message_id`、`user_seq`、`topic_root_execution_id`、`schema_version`、`policy_version` 和 `digest`。快照投影的 `approved_context` 包含 `metrics`、`basis` 和 `interval`，完整语义和约束由 Java 核验。Java 将投影与本轮执行、归属、USER 和 Start 的 `turn_time_anchor` 一起绑定在 `projection_digest` 中。

普通 `TURN` 的内部 `SUCCEEDED` 终帧需要一个经过版本校验的 `context_decision`，并携带一个由本轮 P02 实际执行的工具引用。以下为继承轮次示例。

```json
{
  "version": "p11-sales-evidence-v1",
  "projection_digest": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
  "relation": "CONTINUE",
  "source_execution_id": "801",
  "metric": "GROSS_SALES_AMOUNT",
  "start_time": "2026-11-30T16:00:00.000Z",
  "end_time": "2026-12-01T16:00:00.000Z",
  "time_zone": "Asia/Shanghai"
}
```

- `INDEPENDENT` 的 `source_execution_id` 为 JSON `null`，话题根为当前执行。`CONTINUE` 的来源 ID 是 P01 选定的直接来源，Java 从快照确定原话题根。
- 指标可为 `GROSS_SALES_AMOUNT` 或 `PAID_ORDER_COUNT`，统计口径固定为 `PAID_AT_GROSS`。Java 在许可、P02 领取及 Finish 复核同一来源、当前 Grant 与参数计划，并按核准指标生成公开正文。
- 相对日期依据 Start 锚点按上海自然日计算。新的日期区间完整覆盖旧区间，纯重查保留原 UTC 区间。P01 `server_time` 用于期限与预算检查。
- 已有 04-C 澄清补答成功终帧继续使用 `context_decision: null`。Python 双阶段投影消费和版本化证据输出是 04-D Stage 2 的工作。

### 19.5 04-D Stage 3 内部模型候选核验

此契约用于 `p11-context-v1` 的可信轮次语义分析。INTERPRET 使用 `trusted_turn_extraction` 严格 JSON Schema，从当前 `question` 提取意图、轮次关系及原文证据。独立查询提取原文明示的全部指标和时间。续问提取本轮新增、替换和否定条件。ANSWER 提取本次补答的内容。缺证据的字段为 `null`，引用只来自当前原文。程序依据可信绑定和确定性规则合并历史业务条件。

当当前轮整句已被冻结的确定性语法完整匹配，且 INTERPRET 的意图与轮次关系正确、无额外条件或否定、不存在不支持条件，仅缺少该语法已定位的指标或时间证据时，Python 从原文补全对应证据后再交 REVIEW。明确换指标的续问要求 INTERPRET 提供当前指标引文，漏摘须拒绝。补全保留模型已有的非空引文、意图和轮次关系，REVIEW 仍可否决。

对整句由确定性语法覆盖的续问，语法明确不替换的可选字段（指标或时间）上的不可验证引文不作为证据，程序在 REVIEW 前丢弃；续问承接词以语法定位的原文为准。模型给出的可验证冲突指标或时间不覆盖，继续由后续原文核验拒绝。原始候选、归一化候选和补全/丢弃原因均保留在 Stage 3 报告中。

Stage 3 验收报告分别记录 `raw_semantic_verdict`（原始 INTERPRET 候选）、`semantic_verdict`（补全后的 grounded_plan 与 REVIEW）和 `business_verdict`（真实执行、回执、提交及公开 SSE）。原始候选遗漏仍降低 `raw_target_met`，不得计为原始语义成功，也不得因补全而改写该统计。

REVIEW 接收相同的 `question` 和 `trusted`，以及生产链路归一化后的候选；原始候选仍保留在 Stage 3 报告中。`trusted` 提供时间锚、已核验的历史业务条件（`source.metrics` 为 1–2 个指标），及适用的澄清缺槽与已确认条件。REVIEW 独立对照原文核验候选，用 `trusted_turn_review` 严格 JSON Schema 输出 `verdict` 和 `fields`。判定为 `SUPPORTED` 时 `fields` 为空。`CONFLICT` 或 `UNCERTAIN` 须给出至少一个不重复的问题字段，可选值为 `intent`、`relation`、`relation_evidence`、`metric`、`time`、`negated_time`、`has_other_conditions`、`history`。验收诊断的 `review_candidate_bound` 按归一化后的候选比较，不能用原始候选判定绑定，否则会把已正确执行的业务误记为安全失败。

续问的继承契约是：CONTINUE 中指标或时间为 `null` 不等同于遗漏。可信 `source` 唯一确定该槽位、且当前问题没有对应替换表达时，`null` 表示继承，REVIEW 不得仅因此返回 `CONFLICT`。Python 在冻结语法完整匹配的续问路径上，只对 REVIEW 列出的、且已被确定性合并证明为合法继承的 `metric`/`time` 字段做裁决；关系、承接词、否定、额外条件、来源冲突、多指标无法唯一确定以及明示替换，仍由 REVIEW 否决。合并器另外要求：无明示替换时只有唯一历史指标可继承；多指标或来源冲突一律拒绝，不猜测。Java 独立业务核验、Permit、P02、V003 回执和 Finish 提交屏障不变。

验收分别归档 `raw_candidate`、`repaired_candidate`、`raw_review_verdict`、`inheritance_adjudication`、`effective_review_verdict`、`grounded_plan`、`semantic_verdict` 和 `business_verdict`。原始 REVIEW 回包保留。只有合法继承经 Python 完整校验且成功合并时，才记录 `UNIQUE_TRUSTED_INHERITANCE`、冲突字段、直接来源和该来源的已核验条件。Java 评分将它与上一轮的已提交快照及本轮实际合并计划核对，继续逐项核验业务执行证据。

独立查询未提及必要条件时，可以保留该字段为空并发起澄清。漏摘原文明示条件仍属于冲突。开启新话题、缺乏可信历史或正在等待补答时，澄清路径不从旧话题补齐条件，也不派发销售工具。

结构错误、无效引用、未获裁决支持的冲突、不确定和超限均阻断派发。`SUPPORTED` 后 Python 仍独立核验候选、解析绝对时间区间和合并可信历史。Java 继续独立核验业务计划和当前授权，在许可、P02、V003 回执及 Finish 提交后发布成功 SSE。公开协议和其他语义 Profile 沿用原契约。

**状态**：本契约已用于 Batch 04-d Stage 2-c 和离线验收；Stage 3 真实 Qwen 语义验收仍为 `OPEN`，统一路由与历史继承默认关闭。

---

## 20. Phase 12 Lite-05C · Demo 共享提问额度只读查询

### `GET /api/v1/demo/quota`

- **用途**：为已确认的共享 Demo 访客提供当日（`Asia/Shanghai`）共享提问额度的只读快照展示，不产生任何预留、不加写锁、不增加或重置额度。
- **鉴权与访问边界**：
  - 必须携带有效用户登录 Bearer Token（2 小时 Redis 会话）。
  - 仅允许与服务端配置（`demo.merchant-id`、`demo.user-id`、`SHOPPILOT_DEMO`、`demo`、`MERCHANT_ADMIN`）完全匹配的 Demo 身份访问；普通商家返回 `403 EXECUTION_SCOPE_DENIED`，平台管理员返回 `403 MERCHANT_SCOPE_REQUIRED`，未登录返回 `401 AUTH_REQUIRED`。
  - 不接受任何 Query 参数或请求体，否则返回 `400 PARAM_INVALID`。
- **响应 `data`**：

```json
{
  "business_date": "2026-12-24",
  "time_zone": "Asia/Shanghai",
  "daily_questions_limit": 8,
  "used_questions": 2,
  "remaining_questions": 6,
  "shared": true,
  "snapshot_at": "2026-12-24T10:30:00.000Z"
}
```

- **口径与安全说明**：
  - `daily_questions_limit` 读取服务端有效配置 `demo.daily-questions`，前端禁止硬编码。
  - `used_questions` 为当前 `Asia/Shanghai` 自然日在 `demo_reservation` 表中的只读预留计数快照，`remaining_questions = max(0, daily_questions_limit - used_questions)`。
  - 绝不返回其他访客身份、会话、执行详情或内部计费明细（`cost_fen`、`daily_fen`、`chat_calls` 等）。
  - 返回值仅为查询时快照：全部 Demo 访客共享同一每日预算，并发执行以及每日费用上限、Chat 次数上限、并发上限和其他安全门禁仍可能阻止实际请求；剩余提问次数不代表必然可执行次数。
  - 数据库依赖不可用时返回 `503 DATA_SERVICE_UNAVAILABLE`，前端须显示明确的不可用状态，不得伪装为 `0` 或无限额度。
