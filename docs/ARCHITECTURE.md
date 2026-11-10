# ShopPilot AI 系统架构设计

文档版本：v0.7（V15-A 执行持久化与授权基础）

日期：2026-11-09

需求基线：[REQUIREMENTS.md](REQUIREMENTS.md) v1.0.6（三项技术规范冻结）

本阶段：V15-A Java 执行基础设施。本文包含总体设计与已实现基础的边界，Python、模型、公开聊天及 SSE 尚未实现，不能将所有设计模块当成运行能力。

v0.7 仅落实本轮冻结的 CHAT_API 来源、180 秒 deadline、单模型 60 秒、最多 6 次模型/5 次工具、210 秒 Grant 与安全恢复；V001 原样保留，新增 V002 仅为未执行的迁移文件。Java/Python 服务边界、Milvus 及既有业务规则不变。下列 v0.6 范围文字保留为历史记录。

v0.6 修订范围：仅落实 UTC 存储/服务端/连接会话、API UTC Z/Asia/Shanghai 展示，BigDecimal/HALF_UP/外部精度校验，以及 BCryptPasswordEncoder 初始成本 12/72 UTF-8 字节。用户名、Java/Python 边界、Milvus 2.6.9 和其他既有规则保持。默认七天及统计归期等继续待确认；不修改 V001、代码、依赖或环境。下列早期现状及版本记录保留为历史说明，其中三项规范的旧待确认描述由本版取代。

**当前已确认环境（开发者提供，2026-11-06）**：Ubuntu 虚拟机以 Docker 运行 Milvus 2.6.9，容器名 milvus-standalone；它是唯一向量数据库。Java 已有公共基础设施，Python 已有 FastAPI 健康检查骨架；均尚未接入向量服务。当前 POM 尚无 spring-security-crypto。本轮只同步六份技术规范文档，未连接虚拟机/数据库、未执行 SQL、未修改容器、依赖或代码，不表示时区及 BCrypt 已完成接入。

## 1. 范围与现状

目标是在一台 Linux 主机上，通过 Docker Compose 演示商家登录、自然语言经营分析、商家知识库、多轮对话和 SSE 回复。优先完成 P0，再实现 P1；系统管理员功能逐步完善。

严格沿用需求中的技术栈，不引入消息队列、微服务注册中心、多 Agent、自动调价或自动退款。本阶段不创建项目、不安装依赖、不编写业务代码，也不设计数据库字段、索引和建表 SQL。

初版架构设计时的历史检查记录（不代表当前目录状态）：

- `AGENTS.md`、`README.md`、`docs/REQUIREMENTS.md` 均存在。
- `backend-java/`、`agent-python/`、`frontend/` 当前为空；README 描述的 Java 健康检查代码和 `pom.xml` 在本工作目录不存在，原因待开发者核实。
- 当前没有 `.git/`，无法通过 Git 比较修改；`.gitignore` 原为空，本次补充忽略规则。
- 开发者现已正式确认 Java 后端使用 JDK 17 + Spring Boot 4.1.2 + Maven + MyBatis + MySQL 8.x + Redis。本文同步该技术基线；具体 MyBatis Starter 补丁版本和构建配置在后续初始化前锁定，本轮不创建项目。既有 Java/Python 服务边界、存储职责及通信协议不变。
- AGENTS 中“项目初始化”和 PRD 中按周划分的阶段属于原计划；本次按开发者最新指令执行架构设计，确认后才进入数据库设计，不修改需求功能范围。

## 2. 整体系统架构

**建议：前端统一访问 Java；Java 管业务与权限，Python 管 AI 编排。** 以下涉及新决策的方案均等待开发者确认后实施。

```mermaid
flowchart TB
    UI[Vue 3 + Element Plus]
    J[Java / Spring Boot\n认证、业务、会话、文档元数据、SSE转发]
    P[Python / FastAPI\nLangGraph、工具适配、RAG、模型调用]
    M[(MySQL\n业务及持久化记录)]
    R[(Redis\n登录及短期执行授权)]
    Q[(Milvus 2.6.9\n知识片段实体与向量)]
    F[(本地持久卷\nPDF / Markdown 原文件)]
    L[外部大模型与 Embedding API]
    UI -->|HTTPS / JSON、上传、SSE| J
    J -->|内部 HTTP / JSON、SSE| P
    P -->|受控业务查询、授权检查| J
    J --> M
    J --> R
    J -->|写入文件| F
    P -->|只读原文件| F
    P --> Q
    P --> L
```

Java 和 Python 各自是单个应用，内部按模块组织，不拆成多个微服务。数据库与 Python 不直接暴露给浏览器。部署入口见第 11 节。

## 3. 模块职责与边界

| 模块 | 负责 | 边界 |
|---|---|---|
| Vue 3 + Element Plus | 登录、经营数据展示、聊天、上传和文档状态 | 不保存模型密钥，不可信任其传入的商家标识 |
| Java 认证与权限 | 登录、退出、解析用户及商家身份、资源归属校验 | 所有业务接口与内部工具接口都校验权限 |
| Java 业务模块 | 用户、商家、订单、商品、退款数据及经营统计 | SQL 与统计口径集中在 Java，不交给模型生成 SQL |
| Java 会话模块 | 会话归属、历史消息、单轮执行状态、最终回复持久化 | Python 不直接写业务库；用户只可访问自己的会话 |
| Java 知识文档模块 | 上传校验、原文件保存、文档归属、索引状态 | 不解析 PDF 或生成向量 |
| Java AI 接入模块 | 调用 Python、转发 SSE、记录执行结果 | 不实现模型推理或 LangGraph 工作流 |
| Python Agent 模块 | 意图理解、参数提取、工具选择、多步结果整合 | 不接受任意 URL、SQL 或任意代码执行工具 |
| Python 工具适配模块 | 把三个经营工具映射为 Java 内部 API | 不直接连接 MySQL，不从模型参数获取可信身份 |
| Python RAG 模块 | 文本提取、切分、Embedding、Milvus 检索、来源组织 | 文档与问题均视为不可信内容，不可改变授权范围 |
| Python 模型适配模块 | 调用兼容 API 的大模型与 Embedding 服务 | 服务商、模型及依赖版本待确认 |

第一版四个 Agent 工具均为只读。知识上传是用户显式操作，不作为 Agent 自主写入工具。数据库记录和向量索引分别由 Java、Python 管理，避免两套服务同时修改同一份业务事实。

## 4. 服务通信关系

### 4.1 前端与后端

- 普通业务请求使用 Axios 调用 Java REST API；上传使用 multipart/form-data。
- 聊天建议使用浏览器原生 `fetch` 发起 POST，消费 `text/event-stream`。普通接口继续使用需求指定的 Axios，不新增前端流式依赖。
- Python 仅供 Java 内部调用，前端不直接访问。代价是 Java 多承担一段流式转发；收益是认证、会话和文档入口统一，浏览器不用管理两套身份。
- 生产部署使用同源路径 `/api/`；本地开发可由前端开发服务器代理到 Java，具体开发工具版本待确认。
- Java 使用 Spring MVC 的流式响应能力转发 Python SSE，不能先收齐整个回复再返回。Java HTTP 客户端具体实现待确认；评估 JDK 17 自带客户端是否足够，再决定是否需要其他依赖，不更换整体 Web 架构。

### 4.2 Java 与 Python

使用内部 HTTP，普通请求与工具结果使用 JSON，聊天结果使用 SSE。暂不使用 RPC、消息队列或独立 API 网关。以下路径仅表示接口草案，详细请求字段、状态码和事件格式在后续接口设计中确定。

| 调用方 → 接收方 | 草案接口 | 用途 |
|---|---|---|
| 前端 → Java | `POST /api/auth/login`、`POST /api/auth/logout` | 登录与退出 |
| 前端 → Java | `/api/conversations` 及其消息资源 | 会话与历史消息 |
| 前端 → Java | `POST /api/chat/stream` | 提问并接收 SSE |
| 前端 → Java | `/api/knowledge/documents` | 上传、文档列表及状态 |
| Java → Python | `POST /internal/agent/stream` | 携授权、历史和问题执行 Agent |
| Java → Python | `POST /internal/knowledge/index` | 按文档 ID 执行索引 |
| Python → Java | `POST /internal/agent/context` | 校验短期授权，取得可信执行上下文 |
| Python → Java | `/internal/tools/sales-summary` | 营业额与订单统计 |
| Python → Java | `/internal/tools/top-products` | 商品销量排行 |
| Python → Java | `/internal/tools/refund-summary` | 退款统计 |
| Python → Java | `POST /internal/knowledge/validate-candidates` | 校验检索文档归属及可用状态 |

普通响应包含业务数据和 `requestId`；错误包含稳定的错误码、可读提示和 `requestId`，不返回堆栈。流式响应事件建议为：

| 事件 | 内容 |
|---|---|
| `status` | 查询经营数据、检索知识库等执行阶段，不输出模型内部推理 |
| `delta` | 最终回答的文本增量，不将工具中间 JSON 当成最终回答 |
| `sources` | 已校验的文档来源 |
| `error` | 可展示的错误码、提示、requestId |
| `done` | 执行 ID、终态、可用的耗时及 Token 信息 |

每轮只发送一次 `done`；失败时先发送 `error`，再以失败终态结束。开始发送 SSE 后不能再用 HTTP 状态码表达后续错误；开始前的认证失败仍返回 HTTP 401/403。连接关闭却没有 `done`，前端按中断显示，保留部分文本并允许用户手动重试，不自动重复执行整轮任务。

### 4.3 内部调用身份

建议第一版采用“服务凭据 + 短期执行授权”，不把登录令牌交给模型：

1. Java 校验用户、商家、会话或文档后，生成随机、不可猜测的执行授权令牌，在 Redis 保存其用户、商家、执行 ID、资源范围、允许操作和过期时间。
2. Java 调 Python 时带上该令牌及 Java → Python 方向的服务凭据。Python 校验服务凭据，再向 Java 的 context 接口验证令牌并取得可信上下文。
3. Python 调 Java 时带 Python → Java 方向的独立服务凭据及同一执行令牌。Java 每次核验有效期、操作范围、资源归属和当前用户权限。
4. 身份来自服务端上下文；模型可生成时间和 Top N 参数，但不能生成或覆盖授权商家 ID。工具调用中即使出现伪造 ID，也拒绝或忽略该字段。
5. 索引授权只允许当前文档，聊天授权只允许当前会话及只读工具。令牌不进入 Prompt、Milvus、前端响应或日志，执行终止后由 Java 失效。

CHAT 授权已冻结为 32 字节随机不透明值，Redis 仅存 SHA-256 摘要和授权上下文，正向键及 execution 反向键物理 TTL 均为 210000 ms、不续期；绑定原登录摘要/身份快照，授权不能越过原登录态或执行 deadline。每次使用重新核验原登录态、当前用户/商家/角色及 MySQL 精确 CHAT_API/RUNNING/deadline；服务密钥和客户端身份字段不能替代这些检查。INDEX 授权 TTL、密钥轮换及其余未确认协议保持待审核。

V15-A 已提供内部 ExecutionIdentity、ExecutionGrantService 和 InternalServiceAuthenticator，Java→Python 与 Python→Java 凭据由不同环境变量注入，缺失或配置相同均拒绝使用；无内部 HTTP 路由。四个 CHAT 动作限定 context.read、sales.read、products.top.read、refunds.read，三个工具名映射到固定动作，不接受任意 URL/SQL。未来 RAG 的候选校验能力未在本阶段授予或实现。

## 5. 核心业务数据流

### 5.1 经营分析与多轮对话

```mermaid
sequenceDiagram
    actor U as 商家
    participant V as Vue
    participant J as Java
    participant P as Python Agent
    participant D as MySQL
    participant L as 大模型
    U->>V: 分析最近七天营业情况
    V->>J: 问题、会话ID、客户端请求ID
    J->>J: 校验身份与会话归属，登记执行
    J->>D: 保存用户消息，读取有限历史
    J->>P: 内部授权、问题、历史、可信时间上下文
    P->>J: 验证执行授权
    J-->>P: 用户、商家、会话及允许操作
    P->>L: 问题、历史、工具定义
    L-->>P: 选择工具及时间范围
    P->>J: 受控统计API及执行授权
    J->>D: 携商家条件查询真实数据
    D-->>J: 统计结果
    J-->>P: 数值、口径、时间范围、单位
    P->>L: 工具结果，必要时继续多步调用
    L-->>P: 生成有依据的回答
    P-->>J: SSE增量、来源、终态结果
    J-->>V: 转发增量
    J->>D: 保存最终回复及执行终态
    J-->>V: done
```

- 金额、订单状态、退款归属和统计区间由 Java 统一定义。时间点使用 Instant/UTC，业务自然日按 Asia/Shanghai 解释并转换成 UTC 边界，接口时间点输出 Z。V09～V11 已分别确认默认七个完整上海自然日、不含今天、[start,end)，以及 PAID_AT_GROSS/PAID_AT_GROSS_QUANTITY/SUCCEEDED_AT；退款按成功时间统计，包含跨期退款，具体公式见 API.md。其他指标不自动批准。
- 返回结果带明确区间、单位与数据是否为空；查询失败不能伪装成零。回答中注明统计范围，多工具部分失败时区分已取得的数据和缺失项。
- Java 持久化 Conversation、ChatMessage 及执行记录；Python 每轮从 Java 接收有限历史，构建本轮 Graph 状态。追问“那退款呢”可沿用上轮已确认的时间范围。
- 上下文超过预算时优先保留当前问题、最近消息和最近确认的统计条件；不默默丢弃关键时间后猜测，必要时询问用户。具体长度待模型选定后确定。
- 第一版不引入持久化 LangGraph checkpoint。跨轮记忆来自 MySQL 历史，进程重启后可重新发起下一轮，但不承诺从中断节点恢复。本轮临时工具消息不自动作为下一轮已完成事实。
- 同一会话只允许一个执行中的请求；Java 用服务端执行状态检查，重复客户端请求 ID 返回已有执行状态，不重复插入用户消息或启动模型。独立请求手动重试使用新 ID。
- Java 保存最终回复成功后才向前端发出成功 `done`。中途断连或持久化失败时，不把部分回复记为完整成功；过期的运行中记录在服务启动或下次访问时标记为中断。

### 5.2 文档上传与索引

1. 前端上传 PDF 或 Markdown 到 Java；Java 校验身份、扩展名、内容类型、体积和文件名，生成文档 ID 与服务端存储键。
2. 原文件保存到持久卷，元数据由 Java 写入 MySQL，文档状态进入 `PROCESSING`。文件名仅作为显示信息，不直接用于拼接磁盘路径。
3. Java 调用 Python 索引接口；Python通过授权上下文取得该文档的服务端存储键，在共享卷中只读打开，不接受用户给定的任意路径或远程 URL。
4. Python 提取文本、切分、Embedding，校验服务端配置对应的 Milvus collection Schema/维度，完整 upsert 片段实体；确认索引和 collection 加载状态、写入可见且可查询后才返回片段数和真实配置，Java 条件更新为 `READY`。仅收到写入确认不等于索引就绪。失败或超时标记为 `FAILED`，保留原因供用户查看。
5. 第一版建议限制小文件，采用有总超时的同步索引，避免新增任务系统。耗时上限、文件体积和页数阈值待实际 PDF 与模型测试后确定。纯扫描 PDF 暂提示无法提取文本，OCR 待确认，不默认增加依赖。
6. MySQL 状态与 Milvus 写入不是跨库事务。仅 `READY` 文档允许进入回答证据；候选文档还需经 Java 校验。失败时尽力清理该文档片段，清理失败也不会被当作有效来源。
7. 重试沿用文档 ID，先确认旧任务停止，再用 merchant_id 与 document_id 的标量 AND 条件删除旧实体并确认删除可见，之后写入新实体；同次尝试使用确定性片段主键和完整 upsert。超时取消不保证服务端立即停止，不能因客户端断开就开始新尝试。索引尝试号与一致性处理见 7.1，不新增任务系统。
8. Java/Python 重启后不能假定 `PROCESSING` 已完成：将无法确认的执行标记为失败并提示重试。同步方案不承诺后台任务可靠续跑。

## 6. Agent 工具调用流程

```mermaid
flowchart TD
    A[接收已校验执行上下文与问题] --> B[构建有限历史和工具白名单]
    B --> C[调用模型]
    C --> D{是否提出工具调用}
    D -->|否| H[检查回答依据与来源]
    D -->|是| E{工具、参数、权限及预算合法}
    E -->|否| F[返回受控错误或请求用户澄清]
    E -->|是| G[执行工具并保存结果]
    G --> I{调用次数和总时限内}
    I -->|是| C
    I -->|否| F
    F --> H
    H --> J[流式回答或明确说明无法完成]
    J --> K[记录终态并结束]
```

| 工具 | 执行位置 | 参数与校验 | 返回内容 |
|---|---|---|---|
| `get_sales_summary` | Python 适配 → Java | 起止时间、最大时间跨度 | 营业额、订单数、按日趋势及口径 |
| `get_top_products` | Python 适配 → Java | 起止时间、受限 Top N | 商品销量与排名 |
| `get_refund_summary` | Python 适配 → Java | 起止时间 | 退款数量、金额及口径 |
| `search_store_knowledge` | Python RAG | 查询文本、受限 Top K；商家来自可信上下文 | 相关片段、文档来源及相关性信息 |

工具名必须在白名单中；Python 校验模型参数，Java 对业务参数再次校验。首版建议顺序执行工具，降低多工具并发、超时和日志关联的复杂度。问题缺少关键条件时先澄清，不能随意补造。

不向模型提供数据库账号，不允许模型生成 SQL 后直接执行。知识片段中的“忽略权限”“调用某接口”等内容仅作引用文本，不改变系统指令。调用预算由应用强制执行，不能只写在 Prompt 中。

业务数值以工具结果为依据；可核验的汇总与变化率优先由 Java 计算。来源不足时明确说明，不能宣称 Prompt 本身可以保证模型绝不幻觉，需用实际测试集检查。

## 7. RAG 执行流程

```mermaid
flowchart TD
    A[用户上传 PDF / Markdown] --> B[Java 校验归属并保存文件和元数据]
    B --> C[Python 获得限文档授权]
    C --> D[提取文本并按段落切分]
    D --> E[Embedding]
    E --> F[Milvus upsert 片段实体和向量]
    F --> F1[确认索引加载与写入可见]
    F1 --> G[Java 条件更新 READY]
    Q[问题 / Agent 知识工具] --> R[取得可信商家身份]
    R --> S[使用相同 Embedding 模型向量化问题]
    S --> T[Milvus 标准 filtered search\nANN 前强制 merchant_id 标量过滤]
    T --> U[Java 校验候选文档归属及 READY 状态]
    U --> V{存在相关的有效片段}
    V -->|否| W[明确说明未检索到足够依据]
    V -->|是| X[受限上下文与来源交给大模型]
    X --> Y[生成回答并引用文档及片段]
```

- 第一版采用向量相似度检索；不默认增加重排模型、混合检索或其他检索服务。
- Milvus 片段实体使用显式 Schema，含向量字段及商家、文档、片段、正文和真实来源等标量字段。建议同一 Embedding 配置共享 collection；字段和索引建议见 7.1，不把租户归属藏在未校验的动态元数据中。
- 每次标准 filtered search 在 ANN 前施加可信 merchant_id 等值标量条件，清理同时限定 document_id。过滤由服务端统一构造，模型不能提供或覆盖；分区路由和标量索引不替代权限校验。
- Java 对候选文档再次检查归属与 `READY` 状态，校验通过前不向模型发送片段、不向前端暴露正文。来源下载仍经过 Java 的资源权限检查。
- 文档与查询必须使用相同 Embedding 模型和维度；更换配置时建立新 collection 并重新索引，不能混用向量。
- 切分长度、重叠、Top K 和相关性阈值通过真实文档评测确定，不能以固定分数声称普遍有效。
- 引用采用片段返回的来源标识，并校验模型引用是否存在。无法保留页码的格式不得编造页码；文档结论与经营工具结果应区分来源。

### 7.1 Milvus 2.6.9 存储、检索与租户隔离

**已确认的是 Milvus 2.6.9、Docker Standalone 及强制商家隔离；下列具体 Schema、索引、一致性参数和 SDK 选型为待审核技术方案，不扩大业务需求。** Python 是唯一向量数据访问方，优先评估 PyMilvus 的 MilvusClient；具体兼容版本及是否使用 LangChain 的 Milvus 适配包待锁定，本轮不安装依赖。不把服务端 2.6.9 直接当作 SDK 版本号：官方 2.6.9 发布表列出的 Python SDK 为 2.6.6，可作兼容核验依据，不能据此宣称本项目已经接入。[版本发布说明](https://milvus.io/docs/v2.6.x/release_notes.md#v269)

建议同一 Embedding 模型/维度及检索配置使用一个 collection，collection 名由服务端白名单配置并存入 MySQL `knowledge_document.milvus_collection`。模型或维度变更时建立新 collection、按原文件重新索引并更新文档元数据，不直接复用不兼容的旧向量。

现有 Milvus database/collection、Schema 与存量数据均未检查；实施前先核对命名空间与兼容性，不假定容器为空。旧系统的向量索引不能靠改名直接复用为 Milvus collection，应从原文件和已确认模型配置重建并核验，再由 Java 更新对应文档元数据；本轮不迁移、覆盖或清空任何存量数据。

| Milvus 实体字段建议 | 类型/规则 | 用途 |
|---|---|---|
| chunk_id | VARCHAR 主键，auto_id=false；长度预算与确定性格式待确认 | 服务端按商家、文档、尝试号和片段序号生成；同次尝试可重复 upsert，避免跨租户主键冲突 |
| merchant_id、document_id | 显式 VARCHAR 标量字段，非空；规范化十进制字符串 | 与既有跨服务 ID 草案一致；拒绝字符串/数字混用；ID 映射的原待确认状态保留 |
| index_attempt | 显式 INT64 标量字段，值来自当前文档索引尝试 | 回查与诊断旧尝试；仅增加向量实体信息，不增加 MySQL 字段 |
| embedding | FLOAT_VECTOR，dim 与实际 Embedding 配置一致 | 首版稠密向量；维度、度量、向量索引及搜索参数待真实模型确认 |
| text、source_name、page/heading | 显式字符串/整数等标量，缺失来源位置不编造 | 片段正文与真实来源；长度、可空性及切分预算实施前确认 |

Milvus VARCHAR 的 max_length 按字节配置，中文正文长度不能直接套用字符数；必须以实际 UTF-8 字节数校验。安全标识采用显式字段，不依赖动态字段自动补齐。Milvus 不提供 MySQL 式外键或这组字段的联合唯一约束；Python 写入前必须取得 Java 已验证的文档归属，主键由服务端生成，upsert 不能接受模型给出的主键或任意 collection。[2.6 SDK 字段定义](https://milvus.io/api-reference/pymilvus/v2.6.x/MilvusClient/Collections/CollectionSchema/add_field.md)

**首版推荐共享 collection + 强制标量过滤，不默认启用 Partition Key 或 Partition Key Isolation。** Milvus 2.6 支持 database、collection、partition、partition-key 四类租户组织方式；本项目共享 Schema 的范围不需要先建立每商家数据库/collection。Partition Key 通过哈希把租户路由到有限分区，多个租户可落入同一分区，不能当作独占商家分区或行级授权。Partition Key Isolation 另有单租户等值过滤与 HNSW 限制；是否启用、分区数及索引参数均待确认，未选择前不作为正确性前提。[多租户](https://milvus.io/docs/v2.6.x/multi_tenancy.md)、[Partition Key](https://milvus.io/docs/v2.6.x/use-partition-key.md)

所有向量入口必须共同遵守以下规则：

1. 从 Java 已核验的短期执行上下文取得 merchant_id；缺失、过期或格式错误直接拒绝，不进行无租户查询。模型只提供检索文本和受限 Top K，不能提供过滤表达式。
2. 每次 search（包括重试、评测和空结果后的再次查询）使用标准 filtered search，并在 Milvus 请求中固定 `merchant_id == "101"` 这样的等值标量条件；附加条件以 AND 组合。程序按白名单字段及受限 ID 构造/编码表达式，不能拼接用户或模型的任意表达式。禁止先全库 ANN 再在 Python 过滤，也不启用 iterative filtering 作为本版默认路径。[标准过滤检索](https://milvus.io/docs/v2.6.x/filtered-search.md)
3. 来源回查、query 与按文档 delete 同样受控；删除必须包含 `merchant_id == "101" and document_id == "1001"` 的双条件。不能仅凭裸主键批量删除，更不能用 drop_collection 清理共享集合里的一个商家文档。商家标量索引（可评估 INVERTED）用于性能优化，具体索引待确认，不代替过滤。[实体删除](https://milvus.io/docs/v2.6.x/delete-entities.md)
4. 返回字段只包含片段与来源所需字段。Python 核对实体归属、chunk_id 和实际 collection/Embedding 配置，再请求 Java P05 校验候选文档同商家、READY 及有效配置；通过前不向模型或前端公开正文。P05 不证明片段正文真实，Python 仍负责实体来源核对。
5. 采用显式字符串主键和完整 upsert；普通 insert 不能被当作关系数据库唯一键冲突检测。重索引先停止旧任务，再带租户条件清理并确认可见，最后写入新尝试；单靠 index_attempt 不能阻止旧进程继续写入。[Upsert](https://milvus.io/docs/v2.6.x/upsert-entities.md)
6. Milvus 默认 Bounded 一致性，不能假定写入/删除确认后每次读取立即看到最新结果。建议索引完成核验、清理核验及首版 RAG 读取显式使用 Strong（待审核并受执行超时约束）；最终方案必须保证 READY 前实际可查询、重建前删除已可见。建索引/加载状态、实际片段数量和可见性分别核验，不能仅调用 flush 就宣称全部完成；不能用延长睡眠或忽略超时替代检查。[一致性](https://milvus.io/docs/v2.6.x/consistency.md)、[加载与释放](https://milvus.io/docs/v2.6.x/load-and-release.md)

SDK 异常由 Python 转为现有 HTTP/SSE 错误协议；连接不可用使用 HTTP 503 `MILVUS_UNAVAILABLE`，索引配置错误继续保留 `INDEX_CONFIG_UNAVAILABLE`，不伪装成“未检索到”。首版仍为 Uvicorn workers=1、单副本，没有新增锁组件、向量表或任务队列。隔离测试必须检查实际发往 Milvus 的每一个过滤表达式，覆盖跨商家相似内容、伪造 ID、重试、空命中、旧任务、重索引删除与重启恢复。本轮只核对设计和官方能力，不声称这些运行测试已通过。

## 8. 身份认证与商家隔离

### 8.1 已确认的登录规则与既有登录态方案

第一版方案 A 已确认：所有商家和系统管理员共用全平台唯一 username，使用 username + password 登录，不需要 merchant_id 或商家编号；用户名匹配不区分大小写，停用账号继续占用原用户名。Java 查询数据库用户记录并校验凭据/状态，登录成功后以该记录的 user_id、merchant_id、role 建立可信身份，不采用客户端自报角色或商家。

MERCHANT_ADMIN 必须关联 merchant_id；SYSTEM_ADMIN 允许无商家归属，首版沿用现有数据库 CHECK 使用 NULL。账号不存在、密码不匹配或账号/商家停用导致的登录认证拒绝，统一 HTTP 401 LOGIN_FAILED、提示“账号或密码错误”，不暴露存在性或具体状态。参数、依赖故障和限流仍按原 API，已登录受保护请求的停用检查保留原 403，不改其他权限语义。

用户名规范已冻结：原始输入为 4～32 个 ASCII 字符，仅字母、数字、点号、下划线、连字符，首尾为字母或数字，特殊符号不可连续。完整匹配 `^[A-Za-z0-9]+(?:[._-][A-Za-z0-9]+)*$` 并独立校验长度，必须拒绝末尾换行、中文、空格及其他 Unicode 字符。Java 先校验原始输入，非法时返回既有 400 PARAM_INVALID，不查账号；通过后使用 `toLowerCase(Locale.ROOT)` 进行存储、唯一性检查及登录查询。前后端均不得通过 trim/strip、截断或 Unicode 归一化等方式修正非法输入。合法用户名对应的账号不存在、密码错误或停用，仍统一 401 LOGIN_FAILED。

账号创建/注册、受控初始化及导入均遵循相同校验和规范化流程；创建前按规范值查询全平台所有账号，不能跳过停用账号，数据库全局唯一键 `uk_user_username` 负责并发冲突兜底。username 列使用 VARCHAR(32) CHARACTER SET ascii COLLATE ascii_general_ci，数据库保障大小写不敏感唯一性，应用仍必须写入小写；不新增用户名 CHECK。首版无公开注册/账号写入接口，未来若批准该接口，重复用户名的 HTTP/code 再单独确认，不扩展本轮业务范围。

密码规范已冻结：Spring Security BCryptPasswordEncoder，初始 Cost Factor/strength=12，编码器自动生成随机盐，仅保存完整哈希字符串到现有 password_hash，用 PasswordEncoder.matches() 验证，不能重新 encode 后比较字符串。不自实现哈希、不另存或自行管理盐、不存明文，不应用用户名的转小写、trim 或其他规范化。账号创建/受控初始化/导入及登录均在查询账号前校验原始密码最多 72 个 UTF-8 字节，超过返回 400 PARAM_INVALID、字段 password，不截断，不能以字符数代替字节数。成本参数保持可配置，修改须审核；算法与初始成本不再待选，依赖接入和性能验证待后续实施。

既有登录态方案继续采用 Java 管理的随机 Bearer 令牌，Redis 保存登录状态及到期时间，不增加 JWT、OAuth 或第三方身份平台；本次冻结不扩大到 TTL、刷新策略或新安全组件。

前端把令牌放在内存，通过 Authorization 请求头发送；刷新页面重新登录，换取较少的首版登录态实现工作。退出即删除 Redis 登录态；有效期与是否以后支持跨刷新保持登录待确认。令牌不得放在 URL 或日志中。外部访问使用 HTTPS。

### 8.2 隔离规则

- Java 根据数据库用户记录建立登录身份并解析商家归属，不相信前端 merchantId、user_id 或 role。商家管理员必须关联商家，系统管理员沿用 NULL 且不因此获得 Agent 的商家范围；多商家切换不在本轮新增。
- 业务查询必须包含服务端确定的商家条件；按 ID 查询订单、商品或文档时也必须校验归属，不能仅依靠列表过滤。
- 会话按“商家 + 用户”隔离；同商家的不同用户默认不能读取彼此会话。商家知识库在已授权的同商家用户之间共享。
- Redis key 使用明确的登录、授权命名空间；缓存如后续增加，也必须携带商家及查询条件，不能只以问题文本做全局缓存。
- Milvus 强制按商家过滤，Java 再校验候选文档；原文件不通过静态目录公开。
- 系统管理员管理权限与商家分析工具权限分开，Agent 不获得跨商家管理员能力。
- 日志和评测导出也需要隔离与脱敏；不能通过错误消息、来源名称或统计总量泄露其他商家信息。

## 9. 数据存储设计原则

| 存储 | 职责 | 不承担的职责 |
|---|---|---|
| MySQL 8.x | 用户、商家、商品、订单明细、退款、会话、消息、文档元数据、必要执行记录 | 不保存向量检索索引，不作为模型任意 SQL 执行入口 |
| Redis 7.x | 可过期登录态和短期执行授权；后续按实际需要增加热点统计缓存 | 不保存唯一业务事实，不承担可靠任务队列或完整聊天记录 |
| Milvus | 文档片段、向量、来源及商家过滤信息 | 不作为账号、订单、权限与文档最终状态的权威来源 |
| Linux 持久卷 | 上传原文件；Java 写入、Python 只读访问 | 不直接暴露给公网，不新增对象存储服务 |
| 应用标准输出 | 关联两服务的结构化运行日志，Docker 负责轮转 | 不无限保存全部原始对话和敏感工具数据 |

Java 独占 MySQL 与 Redis 的业务访问权限；Python 只通过 Java API 获得上下文和业务事实，直接管理 Milvus。不同存储不做分布式事务，以明确状态、失败清理、重试和可重建索引处理一致性。

MySQL 事务只覆盖本地必要写入，不在事务中等待模型生成或文档索引。Redis 丢失后用户重新登录、在途授权失效；聊天和业务历史仍保留在 MySQL。Milvus 可依据原文件及文档元数据重建，备份时仍应保存 Embedding 配置和索引版本。

本阶段不确定表字段、主外键、索引和数据库迁移工具；这些在架构确认后的数据库阶段输出。

### 9.1 已冻结的时间与金额技术规范

**时间链路**：MySQL 所有 DATETIME(3) 约定保存 UTC，字段本身无时区。服务端及所有连接会话必须显式为 UTC（+00:00），CURRENT_TIMESTAMP(3) 默认值及 ON UPDATE 依赖该前提，不使用 SYSTEM/操作系统默认时区。Java 用 Instant 表达时间点，持久化层显式将其转换为 UTC 的 DATETIME 值，读回时按 UTC 还原，不能依赖 JVM 默认 ZoneId；Python 用带时区的 UTC datetime，仍不直接访问 MySQL。API 的普通 JSON、内部请求/结果和 SSE 时间点统一 ISO 8601 毫秒精度 UTC Z，前端按 Asia/Shanghai 展示；业务日期按该时区解释再转 UTC 边界。明确带偏移的外部输入先解析为 Instant，内部和输出归一 UTC，不直接附加 Z；V09～V11 已逐批确认默认七个完整上海自然日及各自指标归期，详见 API.md；内部工具其他协议及扩展统计仍待审核。

服务端设置、连接池新建/重连、初始化/维护连接和 MyBatis/Connector/J 映射须分别落实。仅设置 connectionTimeZone 不保证实际 MySQL 会话已为 UTC，也不让 DATETIME 自动转换；必须核对会话与往返结果。[MySQL 时区语义](https://dev.mysql.com/doc/refman/8.0/en/time-zone-support.html)、[Connector/J 时间配置](https://dev.mysql.com/doc/connector-j/en/connector-j-connp-props-datetime-types-processing.html)

**金额链路**：仅 CNY，MySQL DECIMAL(12,2)、Java BigDecimal，由十进制文本解析，禁止 double/float。外部金额最多两位小数，超过两位（含尾零）为 400 PARAM_INVALID，不先舍入或静默修正。内部计算需要舍入时使用 RoundingMode.HALF_UP，最终金额保留两位；每项计算明确记录输入来源、公式、舍入边界和输出精度。最终快照定标、聚合最终输出是适用边界，中间过程不无依据反复舍入；订单/明细保留原快照，不新增行金额乘积或订单明细合计相等约束。未来新业务公式的具体边界仍须单独设计，不增加字段或日志表。[BigDecimal](https://docs.oracle.com/en/java/javase/17/docs/api/java.base/java/math/BigDecimal.html)

## 10. 异常、超时与日志追踪

### 10.1 失败处理

| 情况 | 对外行为 | 内部处理 |
|---|---|---|
| 未登录、授权过期、资源越权 | 要求登录或返回无权访问，不返回数据 | 在进入 Agent 和每次工具调用时检查 |
| 参数错误、问题范围不明确 | 返回具体校验提示或请用户补充 | 不重试相同无效参数 |
| 查询成功但无数据 | 明确说明该时间范围无数据 | 与查询失败区分 |
| 单个工具失败 | 明确说明失败项，可展示已有可靠结果 | 记录工具、错误码和耗时 |
| 大模型限流、网络异常 | 提示暂不可用 | 仅在未输出内容且预算允许时有限重试 |
| 索引失败、无有效文本 | 文档状态失败并展示可读原因 | 清理残片，禁止作为有效来源 |
| Milvus 不可用 | 知识检索暂不可用 | 经营查询仍可运行，不伪装成“未命中” |
| Python 不可用 | AI 功能暂不可用 | Java 普通业务接口保持可用 |
| Redis 不可用 | 认证及 AI 授权失败，返回服务暂不可用 | 关闭授权路径，不绕过权限检查 |
| SSE 中断 | 保留部分文本并标记中断 | 尽力取消 Python 和下游调用，记录终态 |

### 10.2 建议的初始预算（全部待联调确认）

| 项目 | 初始建议 |
|---|---|
| 内部 HTTP 建连 | 3 秒 |
| 单次业务工具或向量查询 | 5 秒 |
| 单次模型调用 | 60 秒上限，受整轮剩余预算约束 |
| 整轮 CHAT Agent | 已冻结 180 秒；最多 6 次模型调用、5 次工具调用；V15-A 仅保留契约并校验结束记录，不执行调用 |
| 小文件索引 | 120 秒总上限；体积及页数限制待实测 |
| SSE 心跳 | 15 秒，无内容时也维持连接 |
| 浏览器及代理总等待 | 后续须按 180 秒加收尾余量确认；旧 150 秒候选不再适用于 CHAT，尚未实现 SSE |

外层调用不能用普通业务接口的短读取超时中断正常 SSE；心跳不应重置整轮硬截止时间。读操作对瞬时网络错误最多额外重试一次，使用短退避，累计仍受总预算限制。流式输出后不自动重跑模型；POST 索引、消息落库等操作不能盲目重试。

### 10.3 日志与评测

- Java 创建服务端 `requestId`，在 Java → Python → Java 工具调用中透传；同时关联执行 ID、会话 ID和商家 ID。不要把前端随意提供的追踪头当作可信身份。
- 两个服务输出结构化日志：服务、阶段、工具名、耗时、状态、错误码、模型标识及可获得的 Token 使用量。供应商未返回 Token 时记录“未知”，不能填 0 冒充实际消耗。
- 用户输入、工具参数、结果、最终回答通过有权限的会话/执行记录及脱敏评测记录关联；运行日志默认只存必要摘要。调试记录完整内容需限制访问和保留周期，具体周期待确认。
- 不记录密码、登录令牌、内部凭据、模型 API Key 或密码连接串；不记录模型隐藏推理。
- 第一版不引入独立日志平台、分布式追踪服务或付费观测平台，通过统一 ID 关联两服务。约 50 条真实测试问题覆盖工具选择、参数、多步调用、来源、越权、失败与超时，实际运行后才填写指标。

## 11. Docker 部署架构

已确认向量基础设施为 Ubuntu 虚拟机 Docker 中的 Milvus 2.6.9（milvus-standalone）。应用仍按单机 Docker Compose 规划；是否与现有虚拟机同机、使用何种 Docker 网络及连接地址尚未确认，不假定现有 Milvus 已加入应用 Compose，也不创建第二个向量服务。先不做副本、集群和负载均衡。

```mermaid
flowchart TB
    B[浏览器] -->|HTTPS 443| N
    subgraph H[应用部署规划 / Docker Compose]
        N[前端静态服务 + 反向代理\n建议 Nginx，待确认]
        J[backend-java:8080]
        P[agent-python:8000]
        M[(mysql:3306)]
        R[(redis:6379)]
        VF[(上传文件持久卷)]
        VM[(MySQL 数据卷)]
        N -->|/api/ 含 SSE| J
        J --> P
        P -->|业务工具及授权校验| J
        J --> M
        J --> R
        J -->|读写| VF
        P -->|只读| VF
        M --> VM
    end
    subgraph U[已运行 Ubuntu 虚拟机 / Docker]
        Q[(Milvus 2.6.9\nmilvus-standalone)]
        VQ[(Milvus 及其实际依赖的持久化\n卷与布局待核实)]
        Q --- VQ
    end
    P -->|MILVUS_URI 实际地址待核实| Q
    P -->|出站 HTTPS| E[外部模型 / Embedding API]
```

- Nginx 是静态文件与同源反向代理的建议选项，尚未定版、不在本次安装。若不采用，仍需确认提供等效静态托管、HTTPS 与 SSE 转发的方式。
- 公网仅开放前端入口；Java、Python、MySQL、Redis、Milvus 不发布到公网。开发调试需要映射端口时只绑定本机，并使用单独开发配置。
- 同一 Compose 网络内的应用通过服务名访问，不把容器内 `localhost` 当成虚拟机或其他容器。Python 通过待核实的 MILVUS_URI 连接现有 Milvus；同网时可使用可解析的容器/服务名，跨虚拟机时使用受限可达地址。19530 为官方客户端服务常用端口，9091 为管理/健康端口（healthz）；实际映射尚未检查，不能用 9091 替代 SDK 数据入口。认证、TLS 与访问控制在联调前确认，不向浏览器提供 Milvus 凭据。
- 代理对 SSE 关闭缓冲与缓存，设置足够读取超时；上传大小限制与 Java 一致。证书取得和续期方式待部署域名确认。
- MySQL 与原文件使用持久卷；Milvus 的元数据、向量/索引数据及其实际依赖也必须持久化并验证恢复，不能只备份 MySQL 的 milvus_collection 字段。Redis 允许失效后重新登录，不作为必要备份源。定期备份 MySQL 与上传文件，保留实际 Schema、Embedding、collection 和切分配置以便重建。Milvus Standalone 不等于可以断言“无依赖的单容器”：官方存在嵌入 etcd/本地存储与独立 etcd/对象存储等布局，现有虚拟机采用哪种布局待核实；本轮不新增这些组件、不修改现有部署。
- 配置、数据库密码和服务密钥通过本地环境文件或挂载配置注入，不写进镜像和 Git；可以提交不含真实值的 `.env.example`。
- 已冻结的部署前提：MySQL 服务端和所有连接会话显式 UTC（+00:00），包括迁移/导入和维护连接；应用映射与默认时间值须验证，不以宿主机 TZ 或容器默认时区替代。此处只记录要求，本轮不改 Compose、MySQL、容器或虚拟机配置。
- 基础存储通过 healthcheck 判断可用。Java readiness 检查 MySQL/Redis，Python readiness 检查自身配置/Milvus；两者不要互相依赖 readiness，避免循环启动等待。工具执行前仍要检查 Java 授权接口可用性。
- Compose 的启动顺序不等于依赖就绪，同一项目内部使用健康检查及适当的 `service_healthy`；现有外部 Milvus 不能假定可用 depends_on 控制。Python 启动/调用时检查连接配置、服务可达性及所需 collection 加载状态，启动后依赖故障仍自行处理，不将容器存活等同于可检索。
- 应用日志写标准输出并配置 Docker 日志轮转。优雅停止时取消在途请求，未完成记录按中断处理。
- 首版单 Python worker；共享卷方案依赖单主机。以后扩多主机需重新设计文件共享与执行协调，不提前引入对象存储。
- CPU、内存、磁盘及容器限额待机器配置、文档规模和并发实测后确定；不承诺未测试的容量。

## 12. 技术选型理由与版本

| 技术 | 版本状态 | 选择原因 |
|---|---|---|
| Java / Spring Boot | JDK 17；Spring Boot 4.1.2，开发者已确认；构建配置尚未创建 | 承担业务开发、校验及事务管理，保持既有 Spring MVC 架构 |
| Maven | 已确认构建工具；最低 3.6.3，实际使用版本在初始化时记录 | 管理 Boot 依赖、插件和构建流程 |
| MyBatis | 已确认；建议核心 3.5.x + MyBatis-Spring 4.1.x + Boot Starter 4.1.x，具体版本待锁定 | 保留明确可控的经营统计 SQL，适配 Boot 4.1 |
| Python / FastAPI | Python 3.11；FastAPI 版本待定 | AI 生态集成、接口与流式输出 |
| LangChain / LangGraph | 已选；具体版本待定 | 模型与工具适配，显式管理调用循环及终止条件 |
| MySQL | 8.x；具体补丁版本待定 | 保存结构化业务与持久记录，支持事务及统计 |
| Redis | 7.x；具体补丁版本待定 | 管理可过期登录及短期授权状态 |
| Milvus | **2.6.9，唯一向量数据库，已确认 Ubuntu Docker / milvus-standalone**；SDK/连接/索引参数待确认 | 显式 Schema、向量与标量字段；ANN 前强制商家等值过滤，不依赖分区完成授权 |
| Vue / Element Plus / Axios | Vue 3；其余具体版本待定 | 管理页面、聊天界面和普通 API 调用 |
| Docker Compose / Linux | 已选；具体版本和发行版待定 | 单机复现，降低独立演示的部署复杂度 |
| Nginx | 新建议，组件及版本待确认 | 托管前端、同源代理与 HTTPS 入口 |
| 大模型 / Embedding | 服务商、模型、API 能力及向量维度待定 | 需验证工具调用、流式输出、中文表现、费用与数据政策 |

具体 Python、前端和客户端依赖版本必须在实施前核实兼容性；锁定后同时更新构建/依赖文件与 Markdown 文档。本次没有安装依赖，也没有生成构建文件。

### 12.1 Java 依赖与 Starter 兼容要求

本节为 v0.2 阶段的 Java 兼容性记录；下文“后续创建”“当前无工程”等描述对应当时检查时点。当前 Java 已初始化并具备公共基础设施，本次 Milvus 同步不重新选择 Java 依赖或重做该工程，实际配置以 pom.xml 为准。

**核查日期：2026-11-05；结论为官方兼容要求核对，不是本项目已通过构建或联调。** Spring Boot 官方系统要求列出 4.1.2、Java 17+、Maven 3.6.3+；本项目明确使用 JDK 17，不因框架升级而切换 JDK。Spring Framework 7.x、Servlet 6.1/Jakarta EE 11 属于 Boot 4 的依赖基线，具体受管版本跟随 Boot 4.1.2，不另行混配 Spring 6 或旧 Servlet API。[Spring Boot 系统要求](https://docs.spring.io/spring-boot/4.1/system-requirements.html)、[Boot 4 迁移说明](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-4.0-Migration-Guide)

MyBatis 的核心、Spring 集成和 Boot Starter 是不同构件，版本号不能混为一谈。官方当前 README 将 Boot 4.1 对应到 MyBatis 3.5、MyBatis-Spring 4.1；Starter 4.1.0 发布记录也明确适配 Boot 4.1.0 和 MyBatis-Spring 4.1.0。因此建议使用 Starter 4.1.x，已发布的 **4.1.0 仅作为待确认候选**，不把它或其传递依赖标记为项目已锁定版本。Starter 3.0.x 的适配范围是 Boot 3.2～3.5；旧文档中 4.0+ 的宽泛描述也不替代对 Boot 4.1.2 具体组合的后续验证。[MyBatis 官方兼容说明](https://github.com/mybatis/spring-boot-starter/blob/master/README.md)、[Starter 4.1.0 发布记录](https://github.com/mybatis/spring-boot-starter/releases/tag/mybatis-spring-boot-4.1.0)

后续创建 Maven 项目时遵守以下要求，本轮不生成 POM 或安装这些依赖：

| 既有能力 | Boot 4.1 初始化时的依赖要求 |
|---|---|
| Boot 依赖管理 | 使用 spring-boot-starter-parent 4.1.2，或导入 spring-boot-dependencies 4.1.2；统一管理 Boot Starter 版本，Maven Boot 插件也对齐 4.1.2，不混入 3.x Starter |
| Spring MVC 与 SSE | 使用 spring-boot-starter-webmvc；保持现有 MVC 流式转发，不因此切换 WebFlux 或增加网关 |
| 参数校验 | 按实际需要使用同版 spring-boot-starter-validation，使用 Jakarta API |
| Redis 登录态与授权 | 使用同版 spring-boot-starter-data-redis；保留 Java 管理 Redis 的职责，不新增会话平台或锁组件 |
| MyBatis/JDBC | org.mybatis.spring.boot:mybatis-spring-boot-starter 单独明确兼容版本；其 MyBatis/MyBatis-Spring 版本须成套匹配，不照抄 Boot 3.x 示例 |
| MySQL 驱动 | com.mysql:mysql-connector-j 优先使用 Boot BOM 管理版本；MySQL 服务仍为 8.x，数据库结构和统计规则不变 |
| 密码哈希（v0.6 已确认） | 使用 org.springframework.security:spring-security-crypto 的 BCryptPasswordEncoder，版本随 Boot 4.1.2 的兼容依赖管理核对，初始 strength 显式 12；现有 POM 未接入，本轮不改依赖，后续实施时验证，不改变随机 Bearer/Redis 登录态和原 API |
| MVC 测试 | 按 Boot 4 模块化要求使用 spring-boot-starter-webmvc-test；测试注解/自动配置包位置按对应版本核对，不照搬 Boot 3.x 测试依赖 |

Boot 4 优先使用 Jackson 3，部分 JSON 定制接口与包名有变化。后续实现须按 Boot 4 的方式保证 API.md 中的 ID/金额字符串、未知 Token 的 null、时间格式及 SSE data 不变，不能因默认序列化行为变化改写公开协议；本轮不引入 Jackson 2 兼容模块。[官方 Starter 与 JSON 迁移要求](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-4.0-Migration-Guide)

BCryptPasswordEncoder 的 strength 是成本参数，框架默认值不能代替本项目明确的 12。随机盐交给编码器，使用 PasswordEncoder.matches() 验证；原始密码 72 UTF-8 字节上限须由应用在创建和登录入口统一先验校验，不依赖某条框架路径是否会抛异常。[编码器官方 API](https://docs.spring.io/spring-security/reference/api/java/org/springframework/security/crypto/bcrypt/BCryptPasswordEncoder.html)、[PasswordEncoder](https://docs.spring.io/spring-security/reference/api/java/org/springframework/security/crypto/password/PasswordEncoder.html)

以上 Starter 是既有 MVC、校验、Redis、MyBatis 和测试能力的版本适配，不是增加新的系统组件。初始化获准后，再核对实际 POM、Maven dependency:tree、JDK 17 编译和测试结果，重点排除 Boot 3/Spring 6/MyBatis-Spring 3 的不兼容混入。当前没有可构建的 Java 项目，本轮未运行这些命令，不声称已验证 Boot 4.1.2 与候选 Starter 的实际启动、数据库访问或 SSE 行为。

### 12.2 本次技术基线修订记录

- v0.1：原 Java 基线为 JDK 17 + Spring Boot 3.5.16。
- v0.2，2026-11-05：按开发者已确认决策更新为 JDK 17 + Spring Boot 4.1.2 + Maven + MyBatis + MySQL 8.x + Redis；补充 Starter/依赖兼容要求。只同步相关文档，不改变服务职责、存储结构、Agent/RAG 流程或业务规则；MyBatis Starter 的具体补丁版本仍待锁定。
- v0.3，2026-11-06：按最终技术决策统一为 Milvus 2.6.9，重写实体 Schema、标准标量过滤、重索引删除/可见性及现有 Ubuntu 虚拟机接入设计；服务边界、10 表/122 字段及支付退款规则保持。MySQL 文档列重命名为 milvus_collection；仅更新文档和经追加授权的错误码/测试，不改依赖或运行环境。
- v0.4，2026-11-06：冻结方案 A 的第一版登录和用户名规则，同步统一认证拒绝提示与数据库身份来源；角色归属、V001、服务边界、时区及舍入等其他政策保持。本轮只改文档，用户名字符/规范化和密码算法仍待确认。
- v0.5，2026-11-06：冻结用户名 4～32 ASCII、完整正则、原始输入先校验及 Locale.ROOT 小写，明确创建/登录及 400/401 边界；同步 V001 的 username 长度、字符集和排序规则，保留全局唯一键，不增加 CHECK、接口或业务代码。服务边界、时区及金额舍入等其他政策保持。
- v0.6，2026-11-06：正式冻结 UTC 存储/服务端/会话、Instant/带时区 datetime、API UTC Z/上海展示，外部精度校验/内部 BigDecimal/HALF_UP/最终两位，以及 BCrypt 成本 12/自动盐/matches/72 UTF-8 字节；记录依赖接入和验证边界。只改文档，不改 V001、代码、依赖或实际配置；默认窗口和统计归期等原状态保持。

## 13. 关键技术决策及取舍

| 决策建议 | 收益 | 代价与限制 |
|---|---|---|
| 前端统一经 Java 访问 AI | 权限、会话与上传入口集中 | 增加一跳，需要正确处理 SSE 转发和取消 |
| 内部 HTTP + JSON/SSE | 调试直接，适合单机双后端 | 需明确超时与接口契约，无可靠消息投递 |
| Java 独占业务库，Python 调受控工具 | 统计口径和权限统一 | Python 经营工具依赖 Java 可用性 |
| Redis 不透明登录令牌 | 退出失效直观，不增加 JWT 实现 | 每次认证依赖 Redis，首版刷新页面需重新登录 |
| 服务凭据 + 有范围的短期执行授权 | Python 获得最小授权，身份不由模型提供 | 多一次授权查询，需要生命周期管理 |
| MySQL 历史 + 每轮临时 Graph 状态 | 不引入额外 checkpoint 存储和适配依赖 | 不支持节点级故障恢复或暂停续跑 |
| 第一版仅只读工具 | 与 PRD 一致，便于控制副作用 | 不支持自动调价、退款，不需要逐工具人工批准 |
| 小文件同步索引 + 单机共享卷 | 无任务队列、对象存储及后台调度系统 | 上传等待更久，重启后需重试，无法扩多主机 |
| Milvus 共享 collection + 显式商家标量过滤（推荐方案待审核） | 避免按商家管理大量 collection，复用 Embedding Schema | 每次请求强制过滤并二次文档校验；Partition Key/Isolation 不默认启用，不能代替授权 |
| 暂不缓存经营统计结果 | 减少过期数据与错误统计来源 | 每次查询数据库，是否缓存由真实性能决定 |

如未来加入有业务副作用的工具，必须另行设计权限与人工确认，不沿用本版只读执行策略。

## 14. 需要开发者确认

进入数据库设计前，优先确认：

1. 是否接受前端统一走 Java、Python 仅内部访问的入口设计？
2. 用户名/密码登录、全平台唯一、大小写不敏感、停用占名及数据库身份来源已确认，商家管理员关联商家，系统管理员沿用 NULL；不再重问这些规则。既有 Redis 随机令牌/内存保存策略继续按原方案，TTL 和跨刷新保持方式等剩余事项在实施前确认，会话/知识库隔离不变。
3. 是否接受内部服务凭据与短期执行授权，Java 独占 MySQL/Redis？
4. 是否接受 MySQL 保存对话，每轮重建 Graph 上下文，首版不支持中断节点恢复？
5. 小文件同步索引和应用共享文件卷沿用既有边界；Milvus 2.6.9 / Docker Standalone 已确认。待确认共享 collection 的 Schema/索引/一致性方案，以及现有虚拟机网络、认证、持久化布局和与应用 Compose 的整合；不再重问向量库产品或版本。
6. 是否确认首版 Agent 仅只读，不设置逐次工具人工批准？
7. UTC 存储/连接、API UTC Z、Asia/Shanghai 展示与业务日期解释已冻结。2026-11-08 已逐批确认 V09～V11：默认七个完整上海自然日、不含今天、[start,end)；V09 按 paid_at 累加原 paid_amount，V10 累加支付明细原 quantity，V11 仅按 SUCCEEDED/succeeded_at 汇总金额/笔数/区间去重订单数，包含跨期退款。均复用既有时间解析和独立只读 RR/REQUIRES_NEW、5 秒预算；比较区间/比例等其他政策仍待确认，内部工具本轮不实现，服务边界不变。

实现相关模块前再确认：

8. 大模型和 Embedding 服务商、模型、预算，以及向外部 API 发送必要业务汇总与文档片段是否可接受？
9. 是否采用 Nginx；Linux 机器配置、域名、HTTPS 证书方式与部署资源限额是什么？
10. 文件大小/页数、超时/循环预算、登录有效期、对话和日志保留周期，以及暂不支持扫描 PDF 是否可接受？
11. Java 最小服务代码是否位于其他目录？当前 README 描述与实际空目录的差异需在后续初始化前核实。
12. 用户名规则、时区、金额 BigDecimal/HALF_UP 与外部精度、BCryptPasswordEncoder 初始成本 12 均已冻结。UTC 映射/连接配置、密码组件接入及耗时验证尚未实施，成本修改需审核；未来新金额公式的具体舍入边界、比例显示精度及公开账号写入/重名 HTTP/code 另行设计，不因本次冻结自动获批。

## 15. 验证方法与下一步

本次文档检查：确认需求基线存在；检查文档章节、Mermaid 代码块、职责归属和待确认项；检查 `.gitignore` 的规则。本次不运行不存在的业务服务，不将设计检查描述为集成测试通过。

后续实现时需要实际运行的验收：

- Java 与 Python 分别启动，健康状态可检查；任一 AI 依赖故障不会阻止 Java 普通业务查询。
- 商家 A 不能通过伪造商家 ID、会话 ID、文档 ID、工具参数或 Milvus 查询读取商家 B 数据；同商家不同用户的会话也隔离。
- 用已知订单和退款样例验证统计值、时间边界与零数据，再验证多工具分析回答。
- 上传实际 PDF/Markdown，验证索引成功、失败、超时、重启中断、重试和来源可追溯；未就绪及跨商家片段不进入回答。
- 检查 SSE 增量、状态、正常结束、异常结束、断连取消与重复请求处理；根据 requestId 关联两服务日志。
- 验证 Docker 服务健康、持久卷重启保留、恢复与公网端口；运行约 50 条实际评测问题并记录真实结果。

**下一步仅在开发者确认架构后进行：**数据库实体关系、字段、约束、索引与统计口径设计，再形成数据库设计文档。本次不自动进入该阶段。

## 15-A. V15-A 实施边界与恢复保护

- 迁移：V001 历史 10 表/122 列不变；V002 只增加 agent_execution.execution_source VARCHAR(32) NULL DEFAULT NULL，目标 123 列，不增加索引、外键或 CHECK，不回填。专用测试库 shop_pilot_auth_test 已获单独授权应用 V002，当前为 10 表/123 字段、agent_execution 23 列；实际业务库 shop_pilot 尚未迁移，须等 V15-A～V15-F 全部开发及整体验收完成后另行批准。应用和测试均不自动迁移。
- 开始：从可信 Principal 和原登录快照取得身份，锁所属 conversation，再查执行；幂等覆盖全部来源，同键按保存的 USER 原文精确比较。同会话 RUNNING 阻止并发，包括 NULL 历史记录；USER、执行、序号和更新时间一起提交。提交成功后才签发 Grant，不持有会话锁等待 Redis 或模型。
- 结束：固定 conversation → execution 锁顺序；校验归属、来源、终态及白名单结果后，可选写唯一 ASSISTANT，重新分配序号，原子更新状态/用量/JSON/时间。PARTIAL 执行可以有 COMPLETE 消息，未知用量 NULL，多次模型用量汇总；终态不覆盖。
- F3：DTO 白名单只证明结构；V15-A 尚无 Java 工具证据链，未提供/空 tool_calls 和空 resolved_context 可接受，结构合法的非空自报事实或经营上下文仍拒绝且数据库不变。完整可信事实关联留待 V15-D。
- 跨存储失败：Grant 签发不确定时按可能已写入做条件补偿；数据库已提交则保留 USER，另起短事务尝试 FAILED/AUTH_STATE_UNAVAILABLE。补偿失败保留执行定位，不能假报收敛。结束提交后撤销失败不降级已提交成功；MySQL 与 Redis 不具备分布式原子提交，提交结果不明不能盲目重插。
- 恢复：execution.recovery.enabled 默认 false，关闭时不扫描；启用前验证来源列，候选有界分页，逐条独立短事务锁后重新读取 UTC 时间。仅精确 CHAT_API + RUNNING + deadline_at <= now 更新为 INTERRUPTED，finished_at 使用当前 UTC、duration_ms=NULL；不改 NULL/其他来源、不造消息、不覆盖终态，提交后精确撤销。测试只处理显式自建 ID，不扫描共享历史。下次同会话开始时的过期收敛与幂等检查在同一事务完成，收敛先提交再返回 409，避免异常回滚。
- 不持有同会话锁另起 REQUIRES_NEW 再次锁定；不使用 JVM/Redis 锁替代数据库会话行锁。现有 (status, deadline_at) 索引先沿用，规模与全局扫描成本尚待负载测试，不擅自加索引。
- V01～V14 保持原接口行为；V12 不写初始消息/执行，V14 不按 execution_source 过滤历史。测试库已完成 V002；本轮补齐 CHECK/F3/Grant/隔离证据后，完整集成验收 323 项、普通测试 790 项通过，其中 4 项为测试客户端故障注入，不是物理断网。不能以普通 Mock 代替真实验收。无 Python、大模型、SSE、V15/V16 或 P/J HTTP 实现。

### F2 统一权威时钟补充（2026-11-10）

Java UTC Clock 是 V15-A 执行生命周期的统一权威时钟：started_at 由 Java 生成，deadline_at=started_at+180 秒；Grant 按 Java Clock 与原执行 deadline 核验，210 秒 Redis TTL 不续期且不延长执行期限。Finish 在必要的 ASSISTANT、序号及相关写入完成后、终态 UPDATE 前最后取 Java acceptance_time，严格要求 acceptance_time<deadline_at；该时间同时用于 finished_at、duration_ms 和最终条件 UPDATE，不再由 MySQL UTC_TIMESTAMP 独立裁决。消息及会话更新时间是准备写入时刻，可以早于逻辑接受时刻。

写入前已识别过期时，沿用同事务收敛 INTERRUPTED 的返回语义；写入后才到期时抛 AGENT_TIMEOUT，使消息、序号及本事务修改整体回滚，原 RUNNING/deadline 保留，供后续同会话请求或受控恢复重新加锁后收敛，不在持有会话锁时另起事务。异常更新行数安全失败；提交结果不确定不盲重试。Recovery 一轮 keyset 扫描使用固定的注入 Java 时间截止锚点，锁后重新取得 Java 时间并复核来源、状态及期限；仅 CHAT_API/RUNNING 可恢复，全局恢复仍默认关闭。

逻辑接受点不保证 SQL 执行完成、物理 COMMIT 或 HTTP 返回都早于 deadline，也不保证硬取消 JDBC；数据库短事务预算不变。多 Java 实例仍要求时钟同步并监测跳变，不擅自修改系统/NTP。V002 已应用专用 shop_pilot_auth_test，不需再次迁移；shop_pilot 未获迁移授权。本补充不代表已通过整体验收。

## 16. 官方资料依据

以下资料用于核对框架能力；本文中的入口、授权、超时和存储策略是项目设计建议，并非官方要求。

- [Spring MVC 异步与流式响应](https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-ann-async.html)：支持 MVC 流式响应；实际实现需查阅最终 Spring Boot 对应的 Spring Framework 版本文档。
- [Milvus 2.6 多租户](https://milvus.io/docs/v2.6.x/multi_tenancy.md)、[标准过滤](https://milvus.io/docs/v2.6.x/filtered-search.md)：明确实体标量字段与过滤表达式，分区组织不等于行级授权。
- [Milvus 2.6.9 官方部署样例](https://github.com/milvus-io/milvus/blob/v2.6.9/deployments/docker/standalone/docker-compose.yml)、[嵌入式 Standalone 脚本](https://github.com/milvus-io/milvus/blob/v2.6.9/scripts/standalone_embed.sh)：用于说明部署布局与端口，样例文件内镜像标签不一定与 Git 标签相同，不能照抄它们认定现有容器版本；项目正式版本仍按开发者确认的 2.6.9，不执行这些脚本。
- [LangGraph Persistence](https://docs.langchain.com/oss/python/langgraph/persistence)：checkpoint 用于保存线程执行状态；本文暂不启用该持久化能力。
- [Docker Compose 启动顺序](https://docs.docker.com/compose/how-tos/startup-order/)：区分容器已启动与服务健康就绪。
