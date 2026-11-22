# ShopPilot AI 数据库设计

版本：v0.9 —— V15-A 执行来源增量迁移设计

日期：2026-11-09

依据：[需求文档](REQUIREMENTS.md) v1.0.6、[架构文档](ARCHITECTURE.md) v0.7；历史初始 DDL 基线保持不变。

本版在已冻结的 v0.8 上增加负责人批准的 execution_source 可空字段设计。V001 历史结构仍为 10 表/122 字段/10 外键/38 CHECK；V002 目标为 10 表/123 字段/10 外键/38 CHECK，agent_execution 从 22 列变为 23 列，不增加索引或其他约束。第 7 节原始建表 DDL 保留为 V001 基线，增量见第 1.4 节；专用测试库 shop_pilot_auth_test 已获单独授权应用 V002，当前为 10 表/123 字段、agent_execution 23 列；实际业务库 shop_pilot 尚未迁移，须等 V15-A～V15-F 全部开发及整体验收完成后另行批准。应用和测试均不自动迁移。其他已确认规则保持。

| v0.4 已确认并继续保留的业务规则 | 正式落点 |
|---|---|
| 方案 A：仅支持全额支付 | paid_at 为空时 paid_amount 为 0；非空时 paid_amount = order_amount；退款、支付后取消都保留原支付金额及 paid_at |
| 所有退款必须基于已支付订单 | Java 校验原订单 paid_at 非空、requested_at >= paid_at；成功时再次校验 succeeded_at >= requested_at 和 succeeded_at >= paid_at，锁单检查成功金额与处理中预留 |
| 零金额可支付成功且计入支付订单数 | 应付与实付均 0、paid_at 非空也计一单，销售额贡献为 0；不能用 paid_amount > 0 判断是否已支付 |
| 首版仅支持 CNY | 全部金额单位为人民币元，使用 DECIMAL(12,2)，不加 currency 字段，不混算多币种；v0.8 另确认外部最多两位/内部 HALF_UP |

**仍待确认的设计方案**包括比较区间/比例等扩展统计、整数映射、数据保留周期及原有部署/向量参数，见第 10 节。2026-11-08 已逐批确认 V09～V11 的默认区间和统计口径，以下只同步直接冲突的旧待确认描述，不改 DDL。UTC/Asia/Shanghai、HALF_UP、BCrypt strength=12 和既有用户名规则均已确认；未来公开账号写入协议另行设计。具体实现和验证以 backend-java/README.md 为准。

## 1. 总体设计

### V15-A 增量结构概览

agent_execution.execution_source 由服务端写入：V15 普通聊天为精确字符串 CHAT_API，历史及未知来源保持 NULL，不回填。来源只用于恢复范围识别，不能替代登录认证、Grant、动作权限或资源归属校验。Java 仍独占业务 MySQL/Redis；不增加第 11 张表。

仅使用指定的 10 张表，不新增支付表、权限关联表、工具日志表、向量片段表或任务队列表：

| 实体 | 物理表名 | 业务用途 |
|---|---|---|
| Merchant | `merchant` | 商家与业务数据归属根节点 |
| User | `sys_user` | 登录账号、密码散列、角色及所属商家；避免使用容易混淆的 user 名称 |
| Product | `product` | 当前商品资料与上下架状态 |
| Orders | `orders` | 订单状态、原始金额快照、下单与支付时间 |
| OrderItem | `order_item` | 成交时的商品名称、价格、数量快照 |
| Refund | `refund` | 同一订单的多次退款记录与成功金额 |
| Conversation | `conversation` | 商家内某个用户的会话及消息排序计数器 |
| AgentExecution | `agent_execution` | 一次用户提问的执行状态、请求去重、工具过程和用量 |
| ChatMessage | `chat_message` | 会话内的用户消息、完整或部分助手回复及来源 |
| KnowledgeDocument | `knowledge_document` | 原文件元数据、归属与向量索引状态 |

Java 独占 MySQL 写入与查询，Python 通过既定内部 API 交回结果；登录态和短期授权仍放 Redis，向量与知识片段仍放 Milvus，原文件仍在持久卷。`agent_execution.tool_calls` 是 Finish 的最终快照字段。08-B3-2 Part 2 单独批准用 V003 增加 Java 权威 P02 回执表。

### P02 权威工具回执（08-B3-2 Part 2）

[V003__add_agent_tool_receipt.sql](../database/migrations/V003__add_agent_tool_receipt.sql) 只新增 `agent_tool_receipt`。V001/V002 与原表保持原样。应用和测试不自动迁移，必须在已批准的目标上先应用 V003 再部署新 P02。缺少回执表时，P02 在认领阶段以既有 503 错误失败，不能绕过认领去查询。

回执用 `execution_id` 外键关联原执行，删除受 `RESTRICT` 保护。`tool_call_id` 保存原 UTF-8 字节，区分大小写和空格。每个执行的调用 ID 和 1～5 的 Java 分配序号分别唯一。Java 写入规范化的三个时间参数，成功结果来自 AnalyticsService；金额和订单量保持既有十进制字符串语义。创建与完成时间采用 UTC 毫秒，耗时单独用单调钟测量。回执不保存原 Grant、服务密钥、Bearer、模型文本或 Python 自报结果。

P02 在短事务里按会话、执行、回执顺序加锁并认领 `PENDING`。确认认领提交后才在锁外运行统计。授权和原执行在查询前后复核，结果事务再次按同一顺序加锁，校验归属、RUNNING 和期限。确定结果才保存 `SUCCEEDED` 或 `FAILED`。超时或依赖错误导致结果无法确认时，允许保存无结果的 `UNKNOWN`；进程退出、授权丢失或结果提交无法核实时可保留原 `PENDING`，不重放统计。相同参数的成功或失败回执从数据库重放，相同 ID 的异参请求拒绝。重复 `PENDING`、`UNKNOWN` 只返回原有脱敏错误。两阶段的提交异常均用独立事务核验本次回执的主键和快照，不能仅凭相同调用 ID 授予查询权。

P02 回执独立于现有 Finish，执行终态或普通 Finish 不修改回执。V003 的真实集成夹具在创建任何测试数据前核验专用目标、UTC、Redis DB 15 和回执结构；护栏通过后只清理本轮自建执行的回执。

### 1.1 公共约定

- InnoDB，默认字符集 `utf8mb4`、排序规则 `utf8mb4_0900_ai_ci`。username 独立使用 ASCII 与 ascii_general_ci；其他机器标识、状态值、存储键继续采用文档指定的区分大小写规则，见 SQL。
- **待确认的整数映射方案**：DDL 暂沿用有符号 `BIGINT`，建议 Java/MyBatis 显式映射为 `Long`，主键使用 `BIGINT AUTO_INCREMENT`，所有引用键保持相同类型。原因、有效范围和跨服务表示见 1.2；本轮不改型、不引入分布式 ID 组件。
- **已确认的金额约定**：首版仅支持人民币 CNY，所有金额以人民币元为单位，统一使用 `DECIMAL(12,2)`，Java 使用 BigDecimal，禁止 double/float 及 FLOAT/DOUBLE，不增加 currency 字段、不混算多币种。外部金额最多两位小数，超限返回 400 PARAM_INVALID，不静默舍入；内部需要舍入时使用 RoundingMode.HALF_UP，最终金额保留两位，详见 6.5。数量仍使用正整数。
- **已确认的时间约定**：所有 `DATETIME(3)` 均保存 UTC 时间值，区分业务发生时间和记录创建时间；DATETIME 本身不携带时区。MySQL 服务端及所有连接会话必须显式为 UTC（+00:00），不能依赖 SYSTEM/操作系统默认时区。Java 使用 Instant，持久化写入时显式转换为 UTC 的 DATETIME 值，读取时按 UTC 还原 Instant，不使用系统默认 ZoneId；MyBatis/Connector/J 的具体映射实现须后续验证。Python 使用带时区的 UTC datetime，不产生 naive datetime。API 时间点输出 ISO 8601 毫秒精度 UTC Z，前端以 Asia/Shanghai 展示。
- 每表都有 `created_at`、`updated_at`：均为 `DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)`，后者带 `ON UPDATE CURRENT_TIMESTAMP(3)`。它们记录行创建和修改时间，不替代支付、退款、执行结束等业务时间。下文各表字段说明统一引用此定义。
- CURRENT_TIMESTAMP(3) 默认值及 ON UPDATE 必须在 UTC 会话执行；初始化、连接池新建/重连、导入及维护连接都须保持该前提。只配置 JVM 时区或 JDBC connectionTimeZone 不等于已设置 MySQL 会话，也不会让 DATETIME 自动转换；须分别落实服务端、实际会话与持久化转换。自然日按 Asia/Shanghai 解释后转换为 UTC 查询边界，不能直接给本地时间附加 Z；V09～V11 的默认七天及指标归期已后续单独确认，见第 8.2 节，其他指标不自动批准。
- 使用真实外键与联合外键，删除/更新行为采用默认的限制行为，不级联删除经营与会话历史。账号、商家、商品采用状态停用；本版不加通用软删除字段、不设计历史清理功能。
- 状态使用可读的 VARCHAR 与 CHECK，不用数据库 ENUM。**MySQL 8.x 且版本不低于 8.0.16 是本 DDL 的硬性兼容要求**，不是可选优化；原因和版本核验方法见 1.3。具体补丁/镜像版本仍待定，本次未生成或修改构建配置。
- 本文的四项已确认业务规则必须落实；其余表结构细节、状态迁移及统计建议仍按各节的待确认标记处理，尚未实施。第 8 节区分已确认的支付事实/零金额计数/CNY 与其他统计建议，不从字段默认值推断确认状态。

### 1.2 BIGINT 与 Java Long 的统一方案

v0.1 使用的无符号 BIGINT 范围为 0～18446744073709551615，Java Long 范围为 -9223372036854775808～9223372036854775807，两者不完全匹配。Connector/J 的通用对象映射对 BIGINT UNSIGNED 使用 BigInteger，对有符号 BIGINT 使用 Long；不能因为当前 ID 较小，就认为无符号类型始终可以安全读入 Long。[Connector/J 类型说明](https://dev.mysql.com/doc/connector-j/en/connector-j-reference-type-conversions.html)

**本节方案仍待开发者确认**：建议采用 MySQL 有符号 BIGINT ↔ Java Long，字段字典与 DDL 暂沿用 v0.3 的一致声明，不重新改型。下列范围、剩余 INT UNSIGNED 映射及跨服务 ID 字符串规则均是该待确认方案的组成部分，不能因本轮确认支付规则而视为已批准。

- 所有 id、merchant_id、user_id、order_id 等引用标识有效范围为 1～Long.MAX_VALUE；主键由数据库从 1 自增产生，Java 不提供手工指定主键入口，并校验外部 ID 为正数。类型本身允许负数，正 ID 是写入约定与 Java 校验，不能宣称 BIGINT 天然禁止负数。
- 序号沿用正数 CHECK；file_size 沿用正数 CHECK；duration_ms、prompt_tokens、completion_tokens 改为有符号后补充可空且非负的 CHECK。未知用量仍为空，不改成零。
- 剩余 INT UNSIGNED 字段不在本轮改型，但它的最大值 4294967295 也超过 Java Integer。因此 quantity、line_no、index_attempt、chunk_count、embedding_dimension 显式映射为 Long，并校验在数据库类型范围内；不直接使用 Integer，也不新增类型处理依赖。
- Java → 前端、Java ↔ Python 的主外键 ID 均使用无前导零的十进制字符串，接收方校验范围；Python 的 int 不反向扩大 Java 可接受范围。Milvus 的 merchant_id、document_id 建议使用显式 VARCHAR 标量字段保持同样规范，见 4.1；这是原 ID 映射草案的延续，仍待确认。Token 和计数不是资源 ID，不因这一规则一律转成 ID 字符串。
- 如果保留无符号 BIGINT，就需统一 BigInteger 或额外限制其上界，增加映射与校验成本；本项目没有使用超出 Long 正数范围的必要，因此不选择该方案。
- 当前仅修改设计稿，未操作任何数据库；如果以后发现已经存在无符号表，必须先核对实际数据范围，再单独设计迁移，不能直接套用这份新库 DDL。

### 1.3 MySQL 版本与约束能力

8.0.16 之前的 MySQL 会解析但忽略 CHECK，无法落实金额、数量、订单状态及索引就绪条件。因此最低版本必须为 **8.0.16**；这只是语法与约束能力下限，不是建议部署这个早期补丁版本。[MySQL CHECK 说明](https://dev.mysql.com/doc/refman/8.0/en/create-table-check-constraints.html)

部署实施时需确认具体 MySQL 8.x 补丁版本及固定镜像标签，不能仅凭“8.x”或浮动 latest 认定兼容；版本锁定后同步部署配置和相关文档。当前尚无待更新的数据库构建/部署文件，本轮不创建这些文件，也不假定 MariaDB 等兼容产品行为相同。

允许在隔离测试库验证后，应核对实际服务器版本、SHOW CREATE TABLE 中的约束以及 CHECK 的 ENFORCED 状态，并使用违反约束的样本验证确实被拒绝。不能只看驱动版本或 SQL 导入没有报错；本次不连接数据库、不执行这些检查。

### 1.4 V002：新增执行来源（测试库已迁移，业务库待单独批准）

版本顺序：先按原 V001 初始化，再由负责人单独授权应用 [V002__add_execution_source.sql](../database/migrations/V002__add_execution_source.sql)。仓库未引入 Flyway/Liquibase，也未配置自动执行迁移；由运维确认连接目标后手工执行，文件不带 USE，不得自动选择开发库。

```sql
ALTER TABLE agent_execution
    ADD COLUMN execution_source VARCHAR(32) NULL DEFAULT NULL,
    ALGORITHM=INSTANT;
```

沿用实际 MySQL 8.0.46 环境。INSTANT 若因目标表条件不满足而失败，应停止并评审，不自动降级 COPY/INPLACE，不重复执行或用 IF NOT EXISTS 掩盖差异；执行前核对结构、备份和元数据锁影响。迁移期间部署顺序是先 Schema，再开放 V15-A 调用，最后另行审核恢复开关。旧 INSERT 显式列名省略本列时保存 NULL；V01～V14 不依赖新列。V15-A Mapper 使用显式 23 列，迁移前调用会失败，不能声称可部署使用。

回滚优先停用 V15-A/关闭恢复并回退应用，保留可空新增列。不要自动 DROP COLUMN；DDL 不是可由普通业务事务回滚的操作，结构回退另行审批。现有 16 个唯一索引、13 个普通索引、10 外键和 38 CHECK 保持不变。

专用测试库 shop_pilot_auth_test 已获单独授权应用 V002，当前为 10 表/123 字段、agent_execution 23 列；实际业务库 shop_pilot 尚未迁移，须等 V15-A～V15-F 全部开发及整体验收完成后另行批准。应用和测试均不自动迁移。上一轮 279 项集成测试通过但覆盖不足；本轮新增 44 项后完整集成验收 323 项通过（含 4 项客户端故障注入），CHECK 实际拒绝以 MySQL 3819 及约束名验证，普通测试 790 项通过。不以元数据检查冒充行为验证。每次写夹具前仍强校验目标、UTC 和来源列，不通过跳过或放宽断言验收。

## 2. 实体关系图

```mermaid
erDiagram
    MERCHANT ||--o{ SYS_USER : has_accounts
    MERCHANT ||--o{ PRODUCT : owns
    MERCHANT ||--o{ ORDERS : receives
    MERCHANT ||--o{ CONVERSATION : owns
    MERCHANT ||--o{ KNOWLEDGE_DOCUMENT : owns
    SYS_USER ||--o{ CONVERSATION : owns
    SYS_USER ||--o{ KNOWLEDGE_DOCUMENT : uploads
    ORDERS ||--|{ ORDER_ITEM : contains
    PRODUCT ||--o{ ORDER_ITEM : referenced_by
    ORDERS ||--o{ REFUND : has_refunds
    CONVERSATION ||--o{ AGENT_EXECUTION : has_turns
    AGENT_EXECUTION ||--o{ CHAT_MESSAGE : produces
    CONVERSATION ||--o{ CHAT_MESSAGE : contains
    MERCHANT {
        bigint id PK
        varchar merchant_code UK
        varchar name
    }
    SYS_USER {
        bigint id PK
        bigint merchant_id FK "system admin may be null"
        varchar username UK "ASCII 4-32; lowercase"
        varchar role
    }
    PRODUCT {
        bigint id PK
        bigint merchant_id FK
        varchar sku
        decimal price
    }
    ORDERS {
        bigint id PK
        bigint merchant_id FK
        varchar order_no
        decimal order_amount "CNY payable"
        decimal paid_amount "CNY full payment including zero"
        datetime ordered_at
        datetime paid_at
    }
    ORDER_ITEM {
        bigint id PK
        bigint merchant_id FK
        bigint order_id FK
        bigint product_id FK
        int quantity
        decimal line_amount
    }
    REFUND {
        bigint id PK
        bigint merchant_id FK
        bigint order_id FK
        decimal amount "CNY refund"
        datetime requested_at "not before order paid_at, checked by Java"
        datetime succeeded_at
    }
    CONVERSATION {
        bigint id PK
        bigint merchant_id FK
        bigint user_id FK
        bigint next_message_seq
    }
    AGENT_EXECUTION {
        bigint id PK
        bigint merchant_id FK
        bigint user_id FK
        bigint conversation_id FK
        varchar client_request_id
        varchar execution_source "V002 nullable; CHAT_API or historical NULL"
        char request_id UK
        varchar status
        json tool_calls
    }
    CHAT_MESSAGE {
        bigint id PK
        bigint merchant_id FK
        bigint conversation_id FK
        bigint execution_id FK
        bigint seq_no
        varchar role
        mediumtext content
    }
    KNOWLEDGE_DOCUMENT {
        bigint id PK
        bigint merchant_id FK
        bigint uploaded_by FK
        varchar storage_key UK
        varchar index_status
        varchar milvus_collection "READY requires actual collection"
    }
```

图中订单至少一条明细是业务约束，单靠外键无法保证，需 Java 在事务内写入。系统管理员没有所属商家，因此商家到用户的关联仅描述商家账号；具体联合键以 SQL 为准。执行正常有一条用户消息和至多一条助手消息，失败时助手消息可不存在。

## 3. 详细字段说明

表中“空”表示允许 SQL NULL；“必填”表示 NOT NULL。未写默认值的必填字段必须由 Java 提供。公共时间字段见 1.1，SQL 包含其完整定义。

### 3.1 Merchant：merchant

| 字段 | 类型 | 空/默认 | 含义 |
|---|---|---|---|
| id | BIGINT | 必填，自增 | 主键 |
| merchant_code | VARCHAR(32) | 必填 | 全局唯一商家业务编码，区分大小写 |
| name | VARCHAR(100) | 必填 | 商家名称，不要求全局唯一 |
| status | VARCHAR(16) | ACTIVE | ACTIVE / DISABLED |
| created_at、updated_at | DATETIME(3) | 公共定义 | 创建、修改时间 |

### 3.2 User：sys_user

| 字段 | 类型 | 空/默认 | 含义 |
|---|---|---|---|
| id | BIGINT | 必填，自增 | 主键 |
| merchant_id | BIGINT | 空 | 商家账号必填；系统管理员必须为空 |
| username | VARCHAR(32) CHARACTER SET ascii COLLATE ascii_general_ci | 必填 | 4～32 个合法 ASCII 字符，应用校验后用 Locale.ROOT 统一存小写；全平台唯一、匹配不区分大小写、停用仍占名 |
| password_hash | VARCHAR(255) | 必填 | BCryptPasswordEncoder 完整编码串，初始 Cost Factor/strength=12，内含自动随机盐和成本；不另存盐、不存明文，不改字段 |
| display_name | VARCHAR(64) | 必填 | 展示名 |
| role | VARCHAR(24) | MERCHANT_ADMIN | MERCHANT_ADMIN / SYSTEM_ADMIN，不新增 RBAC 表 |
| status | VARCHAR(16) | ACTIVE | ACTIVE / DISABLED |
| last_login_at | DATETIME(3) | 空 | 最后成功登录时间 |
| created_at、updated_at | DATETIME(3) | 公共定义 | 创建、修改时间 |

角色与 merchant_id 的对应关系由 CHECK 约束。一个商家可有多个账号，但一个商家账号只归属一个商家；首版不提供迁移账号所属商家的操作。系统管理员不能以其空 merchant_id 创建商家会话或上传文档。

**方案 A 已确认并冻结**：username 在全平台（包括所有商家及系统管理员）全局唯一，登录只提交 username 和 password，不需要 merchant_id 或商家编号。匹配不区分大小写，不同商家也不能分别占用 admin/ADMIN 这一登录名；停用账号继续占用原用户名。账号初始化及未来获准的创建入口均遵守，不新增自助注册需求。

**字符范围、长度和规范化已确认**：原始 username 为 4～32 个 ASCII 字符，仅 A-Z、a-z、0-9、点号（.）、下划线（_）和连字符（-），必须以英文字母/数字开头及结尾，特殊符号不能连续（含不同符号相邻）。统一正则为 `^[A-Za-z0-9]+(?:[._-][A-Za-z0-9]+)*$`，采用完整字符串匹配并独立检查长度；ASCII 范围内字符数和字节数相同。中文、空格、制表、换行、重音字母、全角字符及其他 Unicode 均为非法输入。

账号注册/创建、受控初始化/导入与登录执行相同顺序：先校验原始类型、长度、ASCII 和正则，不合法直接返回 400 PARAM_INVALID，不查询账号；不 trim/strip、不删除空白、不做 Unicode 转换或截断。合法后才使用 Java toLowerCase(Locale.ROOT) 得到小写规范值，创建时写入该值，登录时按该值查询。不能先转小写或 Unicode 归一化再检查，否则可能把本应拒绝的非 ASCII 输入修正为合法值。display_name 仍可中文、可重复，密码不应用用户名转换。

V001 的 username 改为 `VARCHAR(32) CHARACTER SET ascii COLLATE ascii_general_ci NOT NULL`，`UNIQUE KEY uk_user_username (username)` 保留且不包含 merchant_id/status，数据库大小写不敏感并在并发下最终防重，停用记录继续占名。应用仍须统一存小写；列定义不保证最小长度、正则或小写，不新增冗余 CHECK，也不依赖数据库隐式截断/字符替换修正非法输入。

创建前按规范值检查全平台占用（包括停用账号）；冲突拒绝创建，并在最终写入时识别唯一键并发冲突，不能通过预查询取代唯一索引，也不直接暴露数据库原始错误。当前没有公开注册/账号写入 API，受控账号准备应报告重复用户名；未来公开入口的 HTTP/业务码待相应接口设计，不新增错误码。登录格式不合法返回 400 PARAM_INVALID；格式合法但认证拒绝继续统一 401 LOGIN_FAILED。

密码使用 Spring Security BCryptPasswordEncoder，初始 Cost Factor/strength=12，随机盐由编码器自动生成，完整哈希仅保存在现有 password_hash，用 PasswordEncoder.matches() 验证，不能重新 encode 后做字符串相等比较。不自行实现哈希、不另存或自行管理盐、不保存明文。创建/受控初始化/导入与登录均先检查原始密码最多 72 个 UTF-8 字节，超限为 400 PARAM_INVALID，不查询账号，不截断、trim、转小写或归一化；字符数校验不能代替字节数校验。成本参数保持可配置，修改须审核；本轮不接入依赖或自动重哈希历史数据。

Java 完成凭据和状态检查后，从数据库用户行取得 user_id、merchant_id 和 role 并建立登录上下文，不采用客户端自报身份。MERCHANT_ADMIN 必须关联 merchant_id；SYSTEM_ADMIN 允许无商家归属，首版继续按既有 ck_user_role 使用 NULL，本轮不放宽该 CHECK。

唯一索引提供并发防重，VARCHAR 字段本身不证明密码已安全哈希，也不实现登录校验；这些由后续 Java 与受控账号准备流程落实。账号停用保留原 username 和记录，不将停用操作实现为释放用户名。

登录入口账号不存在、密码不匹配或账号/商家停用时统一返回 401 LOGIN_FAILED、“账号或密码错误”，不披露账号存在性和具体状态。参数错误、依赖故障、限流及已登录请求的停用检查仍按 API.md 原有分类处理，本轮不新增错误码。

### 3.3 Product：product

| 字段 | 类型 | 空/默认 | 含义 |
|---|---|---|---|
| id | BIGINT | 必填，自增 | 主键 |
| merchant_id | BIGINT | 必填 | 所属商家 |
| sku | VARCHAR(64) | 必填 | 商家内唯一商品编码，区分大小写 |
| name | VARCHAR(128) | 必填 | 当前商品名称 |
| price | DECIMAL(12,2) | 必填 | 当前标价，人民币元（CNY），非负 |
| status | VARCHAR(16) | ON_SALE | ON_SALE / OFF_SHELF |
| created_at、updated_at | DATETIME(3) | 公共定义 | 创建、修改时间 |

当前名称和价格变化不能回写旧订单快照。下架商品仍保留历史关联。无库存、分类、规格表，避免扩大需求。

### 3.4 Orders：orders

| 字段 | 类型 | 空/默认 | 含义 |
|---|---|---|---|
| id | BIGINT | 必填，自增 | 主键 |
| merchant_id | BIGINT | 必填 | 所属商家 |
| order_no | VARCHAR(64) | 必填 | 商家内唯一业务订单号，区分大小写 |
| status | VARCHAR(16) | CREATED | CREATED / PAID / COMPLETED / CANCELLED |
| order_amount | DECIMAL(12,2) | 必填 | 订单最终应付总额快照，人民币元（CNY），非负；不是优惠前原价，不等同于已确认的营业额口径 |
| paid_amount | DECIMAL(12,2) | 0.00 | 原全额支付金额，人民币元（CNY）；未支付为 0，paid_at 非空时必须等于 order_amount；退款或支付后取消不得修改，见 6.5 |
| ordered_at | DATETIME(3) | 必填 | 下单发生时间，不用导入时间代替 |
| paid_at | DATETIME(3) | 空 | 全额支付成功时刻，是支付事实判断依据；零金额也可非空。PAID/COMPLETED 必填；已支付后 CANCELLED 必须保留；CREATED 必须为空 |
| completed_at | DATETIME(3) | 空 | 当且仅当 COMPLETED 时非空，且不早于 paid_at |
| cancelled_at | DATETIME(3) | 空 | 当且仅当 CANCELLED 时非空，且不早于下单及已有支付时间 |
| created_at、updated_at | DATETIME(3) | 公共定义 | 记录写入、修改时间 |

订单状态与退款状态分离，成功退款不把 paid_amount 清零，也不把历史已支付订单改为“未支付”。本文不实现支付流程，只描述业务数据状态。v0.2 在 SQL 中补全当前状态与时间组合、时间先后校验；状态迁移历史仍由 Java 校验，具体矩阵见 6.4。

本版不拆优惠、配送费与平台结算：order_amount 是来源系统或演示数据给定的应付快照，不要求它一定等于明细总额。净收入、成本、佣金与利润不在现有字段可证明的指标范围内，不能让 Agent 推算成事实。

**方案 A 已正式确认，不支持部分支付**。v0.4 在现有金额上下界和未支付金额约束之外加入全额支付 CHECK；约束组合、零金额以及 Java 写入校验见 6.5。

### 3.5 OrderItem：order_item

| 字段 | 类型 | 空/默认 | 含义 |
|---|---|---|---|
| id | BIGINT | 必填，自增 | 主键 |
| merchant_id | BIGINT | 必填 | 与订单和商品一致的商家 |
| order_id | BIGINT | 必填 | 所属订单 |
| line_no | INT UNSIGNED | 必填 | 订单内行号，正数，同订单内唯一 |
| product_id | BIGINT | 必填 | 当前商品关联；商品用下架代替删除 |
| product_name | VARCHAR(128) | 必填 | 下单时的商品名称快照 |
| unit_price | DECIMAL(12,2) | 必填 | 下单时单价快照，人民币元（CNY），非负 |
| quantity | INT UNSIGNED | 必填 | 成交件数，正整数 |
| line_amount | DECIMAL(12,2) | 必填 | 该行成交金额快照，人民币元（CNY），非负；可能包含行级优惠，不强制等于单价乘数量 |
| created_at、updated_at | DATETIME(3) | 公共定义 | 创建、修改时间 |

不以 product 当前价格乘历史销量重算成交额。相同商品可在一个订单出现多行，因此唯一约束是订单加行号，而不是订单加商品 ID。

### 3.6 Refund：refund

| 字段 | 类型 | 空/默认 | 含义 |
|---|---|---|---|
| id | BIGINT | 必填，自增 | 主键 |
| merchant_id | BIGINT | 必填 | 与订单一致的商家 |
| order_id | BIGINT | 必填 | 关联同商家的原订单，允许一单多次部分退款；所有状态的退款记录都须关联已有支付事实的订单，由 Java 跨表校验 |
| refund_no | VARCHAR(64) | 必填 | 商家内唯一退款单号，区分大小写 |
| status | VARCHAR(16) | PROCESSING | PROCESSING / SUCCEEDED / FAILED |
| amount | DECIMAL(12,2) | 必填 | 本笔退款金额，人民币元（CNY），必须大于零；累计成功金额及处理中预留不得超出原实付额，由 Java 保证 |
| reason | VARCHAR(500) | 空 | 业务退款原因 |
| failure_reason | VARCHAR(500) | 空 | 失败原因，脱敏，不含完整异常堆栈 |
| requested_at | DATETIME(3) | 必填 | 退款申请发生时间；所有退款记录都要求不早于原订单 paid_at，由 Java 跨表校验；也是本行 succeeded_at 的下界 |
| succeeded_at | DATETIME(3) | 空 | 实际退款成功时间，仅 SUCCEEDED 时非空且不得早于 requested_at，由 CHECK 保证；不得早于原订单 paid_at，由 Java 跨表校验 |
| created_at、updated_at | DATETIME(3) | 公共定义 | 记录写入、修改时间 |

本版是订单级退款，不增加退款明细表；能够统计退款金额、退款笔数、去重退款订单数，不能精确得出某商品退了几件。商品排行建议先使用成交件数，不能把订单级退款随意分摊给商品。

同一订单的成功退款总额不能超过 paid_amount。CHECK 不能完成跨行求和；未来写入/导入退款时，Java 必须锁定原订单，检查已成功金额和处理中预留金额，再在同一事务内更新。Agent 无退款写权限。

所有退款记录，包括 PROCESSING、FAILED 和 SUCCEEDED，均要求原订单 paid_at 非空且 requested_at 不早于原 paid_at；成功时还要求 succeeded_at 不早于 requested_at 及原 paid_at。联合外键仅保证订单存在且同商家，跨表支付事实与时间必须由 Java 校验，见 6.6。

### 3.7 Conversation：conversation

| 字段 | 类型 | 空/默认 | 含义 |
|---|---|---|---|
| id | BIGINT | 必填，自增 | 主键 |
| merchant_id | BIGINT | 必填 | 所属商家 |
| user_id | BIGINT | 必填 | 会话拥有者，必须是该商家的用户 |
| title | VARCHAR(200) | 空 | 会话标题，可后续由首问截取，不要求新增模型调用 |
| next_message_seq | BIGINT | 1 | 下一个消息序号，分配后递增，允许因失败产生空洞 |
| created_at、updated_at | DATETIME(3) | 公共定义 | 创建时间；新增消息时 Java 显式刷新 updated_at |

不在这里重复保存完整历史或工具结果，不增加持久化 Graph 状态。会话只归拥有者访问，同商家其他账号也不能读取。

### 3.8 AgentExecution：agent_execution

| 字段 | 类型 | 空/默认 | 含义 |
|---|---|---|---|
| id | BIGINT | 必填，自增 | 一轮 Agent 执行主键 |
| merchant_id、user_id、conversation_id | BIGINT | 必填 | 归属三元组，必须匹配同一会话 |
| client_request_id | VARCHAR(64) | 必填 | 同一用户同一会话内请求幂等键，区分大小写 |
| execution_source | VARCHAR(32) | 空，默认 NULL；V002 新增 | 服务端普通聊天填写 CHAT_API；历史/人工未知来源保留 NULL，不回填；不是授权凭据 |
| request_id | CHAR(36) | 必填 | Java 生成的 UUID 追踪 ID，全局唯一；不是访问凭据 |
| status | VARCHAR(16) | RUNNING | RUNNING / SUCCEEDED / PARTIAL / FAILED / INTERRUPTED |
| started_at | DATETIME(3) | 必填 | 执行开始时间 |
| deadline_at | DATETIME(3) | 必填 | V15 聊天固定 started_at + 180 秒；Grant 不延长该截止时间，不代表阻塞中的数据库操作可被硬取消 |
| finished_at | DATETIME(3) | 空 | 终态时必填 |
| duration_ms | BIGINT | 空 | 实测执行耗时毫秒数，未结束或不可测时为空 |
| model_provider | VARCHAR(64) | 空 | 实际使用的大模型服务商，未调用模型时可空 |
| model_name | VARCHAR(128) | 空 | 实际大模型标识，不写待定的虚构模型名 |
| prompt_tokens、completion_tokens | BIGINT | 空 | 本轮所有模型调用的输入、输出用量；未完整获得时为空 |
| model_usage | JSON | 空 | 各次模型调用的实际用量数组；缺失值为 null，可记录供应商口径 |
| tool_calls | JSON | 空 | 按执行顺序保存工具名、参数、结果、状态、耗时的数组 |
| resolved_context | JSON | 空 | 本轮实际解析的时间区间、时区、统计口径标识等，支持追问继承 |
| error_code | VARCHAR(64) | 空 | 稳定错误码；成功通常为空 |
| error_message | VARCHAR(500) | 空 | 可展示且已脱敏的失败/部分失败说明 |
| created_at、updated_at | DATETIME(3) | 公共定义 | 创建、修改时间 |

SUCCEEDED 表示完整完成；PARTIAL 表示部分工具失败但已生成有依据的部分回复；FAILED 表示未能完成；INTERRUPTED 表示断连、重启或取消导致中断。HTTP/SSE 的最终事件将在接口阶段定义，不在本次修改架构协议。

工具数组元素建议包含 call_id、tool_name、arguments、result、status、duration_ms、error_code。对记录设置体积上限并在截断时显式标记，首版保留受限的完整统计结果与脱敏检索摘要，不保存无限量工具正文，不保存隐藏推理、密钥或授权令牌。

总 Token 不能只累加最后一次调用；若任一次用量未知，汇总字段为空，已知的分项仍保存在 model_usage。总量可由两个汇总字段计算，不另设重复 total_tokens。最终回答只保存在 chat_message，通过 execution_id 关联，避免两份答案不一致。

V15-A 已实现开始/结束执行的 Java 内部服务能力，未开放 V15/V16 HTTP 或 SSE。client_request_id 使用 `[A-Za-z0-9._:-]{1,64}` 完整匹配；同键 USER 原文按 Java String.equals 精确比较，不 trim、不改大小写或 Unicode。幂等和 RUNNING 检查覆盖全部来源，包括 NULL；同会话只能一个 RUNNING，不同会话独立。

所有写入遵循 conversation → agent_execution 锁顺序，锁及写入绑定可信 merchant_id + user_id + conversation_id。USER 消息与新执行、next_message_seq 递增、updated_at 同一短事务提交；ASSISTANT 在结束事务重新分配序号，不提前预留，溢出拒绝，失败全部回滚。数据库唯一键继续保证每执行每角色至多一条。PARTIAL 执行允许 COMPLETE 消息；没有有效文本时可不写助手消息。

结束事务校验终态、来源快照、Token 分项和工具 JSON：未知用量为 NULL，多调用汇总检查 Long 溢出；仅持久化白名单字段及已脱敏稳定错误，不保存凭据、内部推理或任意工具。来源保存前核验本商家 READY 文档及原文件名；这不能证明 Milvus chunk 正文真实性，后续 Python/RAG 仍须完成既定来源校验。V14 继续读取历史快照，不因新增执行来源过滤旧消息。

Grant 在 MySQL 提交后签发，两个 Redis 摘要/反向键各 210000 ms、不续期，绑定原登录摘要与身份快照；每次使用重新核验登录态、当前用户/商家及数据库 CHAT_API/RUNNING/deadline。签发失败保留 USER，另起短事务条件收敛 FAILED/AUTH_STATE_UNAVAILABLE；补偿未确认时保留定位等待恢复。结束提交后撤销，撤销失败不改写已提交终态。MySQL 与 Redis 没有分布式事务。

恢复默认关闭，启用前必须核验来源列。候选查询有界分页，逐条短事务先锁会话再锁执行，重新读取 UTC 时间并检查精确大小写 CHAT_API、RUNNING、deadline_at <= now。只更新符合条件者为 INTERRUPTED，不补写助手、不伪造耗时（duration_ms=NULL）、不覆盖终态；NULL/其他来源永不自动恢复。现有 (status, deadline_at) 索引沿用，V002 不加索引；全量规模及来源过滤成本留待真实 EXPLAIN/负载验收。

### 3.9 ChatMessage：chat_message

| 字段 | 类型 | 空/默认 | 含义 |
|---|---|---|---|
| id | BIGINT | 必填，自增 | 主键 |
| merchant_id、conversation_id | BIGINT | 必填 | 会话归属 |
| execution_id | BIGINT | 必填 | 关联该会话内一次执行 |
| seq_no | BIGINT | 必填 | 会话内消息序号，正数且唯一 |
| role | VARCHAR(16) | 必填 | USER / ASSISTANT，仅持久化用户可见消息 |
| content | MEDIUMTEXT | 必填 | 用户输入、完整或已保存的部分助手回复；空字符串不等于执行成功 |
| status | VARCHAR(16) | COMPLETE | COMPLETE / PARTIAL；用户消息必须 COMPLETE |
| sources | JSON | 空 | 助手回复引用来源数组，用户消息为空 |
| created_at、updated_at | DATETIME(3) | 公共定义 | 创建、修改时间 |

同一 execution_id 每个 role 至多一条，防止重试重复落用户消息/助手回复。sources 保存 document_id、chunk_id、来源名、真实可得的页码/标题等快照，不把跨存储 JSON 字段当作数据库外键；来源在保存时由 Java 校验归属与状态。V14 历史展示按已存快照校验并投影，不逐次查询当前知识文档状态，不因文档后续改名或变更而改写历史引用；下载时重新验证当前身份、商家归属、权限及文档状态。快照可空、白名单字段和坏数据处理遵循 API.md 的 V14 已确认契约，不改变本表字段或 CHECK。

部分助手回复允许只在终止时保存，不要求每个 SSE token 写库。后续构建上下文只选合适的已完成回复，并结合执行终态；PARTIAL/FAILED/INTERRUPTED 结果不能当作完整事实继承。

### 3.10 KnowledgeDocument：knowledge_document

| 字段 | 类型 | 空/默认 | 含义 |
|---|---|---|---|
| id | BIGINT | 必填，自增 | MySQL 文档主键，对应 Milvus 实体的 document_id 标量字段，不是向量实体主键 |
| merchant_id | BIGINT | 必填 | 所属商家 |
| uploaded_by | BIGINT | 必填 | 同商家的上传用户 |
| original_filename | VARCHAR(255) | 必填 | 展示名称，不能当磁盘路径 |
| file_type | VARCHAR(16) | 必填 | PDF / MARKDOWN |
| storage_key | VARCHAR(255) | 必填 | 服务端生成的全局唯一 ASCII 存储键，不含任意用户路径 |
| file_size | BIGINT | 必填 | 文件字节数，必须大于零 |
| content_sha256 | CHAR(64) | 必填 | 原文件 SHA-256 十六进制摘要；不作全局去重约束 |
| index_status | VARCHAR(16) | PROCESSING | PROCESSING / READY / FAILED |
| index_attempt | INT UNSIGNED | 1 | 索引尝试序号，每次重试递增，拒绝旧尝试回写 |
| index_started_at | DATETIME(3) | 必填 | 当前索引尝试开始时间 |
| index_deadline_at | DATETIME(3) | 必填 | 当前尝试硬截止时间 |
| index_finished_at | DATETIME(3) | 空 | READY/FAILED 时必填 |
| chunk_count | INT UNSIGNED | 空 | READY 时为正数，失败不以 0 冒充有效空文档 |
| embedding_provider | VARCHAR(64) | 空 | 实际向量化服务商，READY 时必填 |
| embedding_model | VARCHAR(128) | 空 | 实际 Embedding 模型，READY 时必填 |
| embedding_dimension | INT UNSIGNED | 空 | 向量维度，READY 时为正数 |
| milvus_collection | VARCHAR(128) | 空 | 实际 Milvus collection 名，服务端配置；READY 时必填且须匹配 Schema、模型维度和可检索状态；本轮仅重命名，不改变类型或可空性 |
| chunking_config | JSON | 空 | 实际切分参数对象，READY 时必填，便于重建 |
| error_code、error_message | VARCHAR(64)、VARCHAR(500) | 空 | 索引失败码与脱敏说明 |
| created_at、updated_at | DATETIME(3) | 公共定义 | 上传记录时间、修改时间 |

不在 MySQL 保存 PDF 正文、知识片段或向量。相同文件可被不同商家独立上传，不能因全局摘要去重泄露其他商家的文件存在性。模型配置未知时字段保持空，而不是填虚构值。

## 4. 主外键、唯一约束与商家隔离

所有表的 id 是主键。下面的商家联合唯一键虽然可由全局主键推导，仍显式建立，供联合外键引用，避免依赖非唯一父键行为。

| 子表外键 | 父表唯一键 | 保证 |
|---|---|---|
| sys_user.merchant_id、product.merchant_id、orders.merchant_id | merchant.id | 商家存在 |
| order_item.(merchant_id, order_id) | orders.(merchant_id, id) | 明细与订单同商家 |
| order_item.(merchant_id, product_id) | product.(merchant_id, id) | 明细与商品同商家 |
| refund.(merchant_id, order_id) | orders.(merchant_id, id) | 退款与原订单同商家 |
| conversation.(merchant_id, user_id) | sys_user.(merchant_id, id) | 会话拥有者属于该商家 |
| agent_execution.(merchant_id, user_id, conversation_id) | conversation.(merchant_id, user_id, id) | 执行与会话拥有者一致 |
| chat_message.(merchant_id, conversation_id, execution_id) | agent_execution.(merchant_id, conversation_id, id) | 消息与执行、会话同商家 |
| knowledge_document.(merchant_id, uploaded_by) | sys_user.(merchant_id, id) | 文档上传者属于该商家 |

消息不重复存 user_id，拥有者通过 execution/conversation 获取；也不用额外的 conversation 外键重复同一条约束链。除系统管理员用户外，所有业务记录沿非空外键链归属商家。

主要业务唯一约束：merchant_code、username、(merchant_id, sku)、(merchant_id, order_no)、(merchant_id, order_id, line_no)、(merchant_id, refund_no)、(merchant_id, user_id, conversation_id, client_request_id)、request_id、(merchant_id, conversation_id, seq_no)、(execution_id, role)、storage_key。

**外键只限制写入关系，不提供读权限隔离。** Java 必须从可信登录/执行上下文取得 merchant_id，列表、详情、更新和统计都带商家条件；会话还要带 user_id。数据库账号拥有全库读取能力，因此不能宣称 MySQL 已实现自动行级权限。Python 不直接连接 MySQL，系统管理员权限也不授予 Agent。

### 4.1 Milvus 多租户隔离的落地约束

产品和服务端版本已确定为 Milvus 2.6.9；推荐同一 Embedding 配置共享 collection，使用**显式 merchant_id 标量字段 + 每次请求的强制等值过滤**。具体 Schema、标量/向量索引及一致性参数仍按 ARCHITECTURE.md 第 7.1 节待审核；本轮不增加 MySQL 向量表，不改变商家隔离要求。

1. 向量实体建议以 chunk_id VARCHAR 为显式主键（auto_id=false），merchant_id、document_id 为非空 VARCHAR 标量，index_attempt 为 INT64 标量，并保存向量、正文和真实来源。商家、文档 ID 使用原十进制字符串草案，例如 `"101"`；类型映射仍待确认，实施后写入与过滤必须严格同型。MySQL 文档 id 对应实体 document_id，不直接作为所有片段的主键。
2. Python 从 Java 核验的短期执行上下文取得 merchant_id，RAG 入口统一构造不可缺省条件；缺失、过期或格式错误直接拒绝。collection 及模型配置来自服务端白名单，不接受模型、问题文本或浏览器提供的可信身份/表达式。
3. **每次标准 filtered search 都将 `merchant_id == "101"` 一类表达式交给 Milvus，在 ANN 前限定实体集合。** 首次、多次工具、重试、空结果再查及评测均执行；其他条件与租户条件 AND 组合，不能覆盖、OR 放宽或省略。禁止先全库检索后仅在 Python 过滤。[标准过滤](https://milvus.io/docs/v2.6.x/filtered-search.md)
4. query、来源回查与 delete 也必须带可信商家过滤；按文档清理额外包含 document_id 等值条件，不能只按裸主键或 drop_collection 清理共享集合。upsert 不带检索过滤，必须先验证归属并使用包含商家/文档范围的服务端确定性主键，防止覆盖他人实体。[实体删除](https://milvus.io/docs/v2.6.x/delete-entities.md)
5. Partition Key 将值哈希路由到分区，不能保证一商家一物理分区，也不提供逐行 RBAC。首版不默认启用；可选 Partition Key Isolation 有单租户等值和 HNSW 限制，后续评估不能替代强制过滤。标量索引也只改善性能。[多租户与分区](https://milvus.io/docs/v2.6.x/use-partition-key.md)
6. 模型接收前，Java P05 复核文档商家、READY 及有效配置，Python 再核对实体归属、chunk_id、collection/Embedding 和真实来源。MySQL 没有片段表，不能用 P05 或联合外键声称已验证向量正文；这也不免除 Milvus 请求的租户条件。
7. Milvus 默认 Bounded，写入/删除确认不等于每次读取即时可见。建议对索引完成、旧实体清理核验和首版 RAG 查询显式使用 Strong（待审核）；无论最终选哪种参数，READY 前必须确认索引/加载可用和本次实体可查，重索引前确认旧实体删除可见。过程受截止时间限制，不以反复 flush 或固定睡眠代替验证。[一致性](https://milvus.io/docs/v2.6.x/consistency.md)
8. 不向浏览器或模型下发 Milvus 凭据。未来负例包括 A/B 相似内容、同摘要、伪造 ID、授权缺失、空结果重试、主键覆盖、迟到写入、删除可见性和重启；检查每个实际 search/query/delete 的表达式。未运行前不宣称隔离已验证。

## 5. 索引设计及原因

主键和唯一键本身就是索引。SQL 显式列出查询及外键需要的索引，不给每个字段单独建索引，不索引大文本、工具 JSON 或低选择性的单独状态字段。

| 表 | 主要查询/普通联合索引 | 用途 |
|---|---|---|
| sys_user | (merchant_id, id) 唯一键 | 同商家账号及联合外键 |
| product | (merchant_id, status, id) | 按商家列出在售/下架商品并分页 |
| orders | (merchant_id, ordered_at, id) | 下单时间订单数、订单趋势 |
| orders | (merchant_id, paid_at, id) | 按支付时间统计候选订单与关联明细 |
| order_item | (merchant_id, order_id, line_no) 唯一键；(merchant_id, product_id) | 从筛选订单连接明细；按商品查历史及外键支持 |
| refund | (merchant_id, order_id) | 查订单退款、检查累计成功金额 |
| refund | (merchant_id, status, succeeded_at, order_id) | 商家内成功退款时间范围及去重订单统计 |
| conversation | (merchant_id, user_id, updated_at, id) | 当前用户会话列表与稳定分页 |
| agent_execution | (merchant_id, conversation_id, status, id) | 会话内执行状态检查与历史 |
| agent_execution | (status, deadline_at) | Java 内部扫描过期运行记录，不对外开放跨商家查询 |
| chat_message | (merchant_id, conversation_id, seq_no) 唯一键 | 按序分页读取有限历史 |
| knowledge_document | (merchant_id, created_at, id) | 商家文档列表 |
| knowledge_document | (index_status, index_deadline_at) | 内部恢复过期索引尝试 |

其他联合唯一键用于父表引用或幂等约束，完整定义见 SQL。索引遵循左前缀；订单状态可先在时间范围内过滤，不为每种状态/时间组合建立重复索引。V09～V11 使用已确认的支付/退款成功时间口径；未来若另行批准完成时间指标，再根据真实查询 EXPLAIN 评审 completed_at 索引。

时间筛选使用 `time_column >= :start AND time_column < :end`，先过滤后按业务日聚合；不要在 WHERE 中给索引时间列套 DATE/时区转换函数。销量排行通常需从时间过滤后的订单连接明细并聚合，不能声称某个单独索引可以消除所有排序与聚合。

## 6. 状态、事务与一致性

### 6.1 会话与执行

1. Java 开启短事务，以 merchant_id、user_id 和 id 锁定 conversation 行。先查该会话同一 client_request_id：存在则返回已有执行；同键不同问题拒绝，不把它当成新请求。
2. 检查是否有未结束执行；同一会话已有 RUNNING 时不创建第二个执行。所有创建路径都必须持有同一会话行锁，避免“先查后插”的并发竞态。
3. 插入 RUNNING 执行及唯一 USER 消息，使用 next_message_seq 分配序号并递增，提交后才调用 Python。此时没有外部调用占用 MySQL 锁。
4. 完成后重新锁定会话，在同一个短事务中保存 ASSISTANT 消息、分配序号、更新执行终态与会话更新时间，提交成功后才发最终成功 done。
5. 断连或重启按架构标记 INTERRUPTED；能取得的部分回复可保存为 PARTIAL 消息，不能假装 COMPLETE。通过 `WHERE status = 'RUNNING'` 的条件更新避免晚到结果覆盖终态。

“同会话单执行”由 Java 行锁协议保证，不由一个只按 status 的普通索引保证；本版不引入额外锁表或 Graph checkpoint。终态只允许从 RUNNING 迁移，手动重试建立新的执行和请求 ID。

### 6.2 文档索引

首次保存文件后建立 PROCESSING 文档，执行索引不占数据库事务。成功时校验所有模型/集合信息并标 READY，失败标 FAILED。重试时按 `id + merchant_id + index_attempt + 原状态` 条件更新，递增尝试号并清空上一尝试的完成、数量和错误信息。

index_attempt 防止迟到结果更新 MySQL，**不能单独阻止旧任务继续写 Milvus**。先确认旧尝试停止，再用商家与文档 AND 表达式清理并核验删除可见，使用确定性主键完整 upsert 新尝试。确认 Milvus 索引/collection 加载、本次实体实际可查后，Java 才按尝试号条件标 READY。Strong 是待审核的一致性建议，默认 Bounded 不能被当作即时读写保证。无法确认旧任务停止或数据可见性时不启动新尝试/不标 READY；Java 状态核验仍不构成跨库事务。

### 6.3 数据库与 Java 的约束分工

数据库保证主外键、唯一性、非负金额、正数量、合法状态、既有订单状态时间矩阵、未支付金额为零、全额支付相等，以及退款本行状态/成功时间一致性和 succeeded_at >= requested_at。Java 必须实施同样的已确认支付校验，并保证所有退款记录对应已支付订单、requested_at >= 原 paid_at、成功时两项时间下界及累计成功退款/处理中预留上限。

Java 还承担原有应用职责：权限、订单至少一个明细、状态迁移、已有支付事实不可被退款或取消抹除、每次执行一个用户消息、JSON 内部字段和资源限制。其他尚未确认的状态迁移、类型映射等仍是设计提案，不因本轮确认而自动批准。

CHECK 不能读取其他数据表或跨行求和，联合外键不能证明订单已支付。不能复制 paid_at 到 refund 或增加触发器来伪造这些保证；沿用 Java 管理业务数据的架构。历史经营记录原则上不物理删除，未来清理方案另行评审。

### 6.4 订单状态、支付与完成时间

下表在 v0.3 的状态/时间设计上，仅同步已确认的全额支付及事实保留规则，不新增状态或字段。完整状态迁移与完成/取消语义仍待确认；本轮已确认的支付、零金额和已支付后取消保留事实规则不再作为建议。

| 状态 | paid_at | completed_at | cancelled_at | paid_amount |
|---|---|---|---|---|
| CREATED | 必须空 | 必须空 | 必须空 | 必须为 0 |
| PAID | 必填 | 必须空 | 必须空 | 必须等于 order_amount，允许二者均为 0 |
| COMPLETED | 必填 | 必填 | 必须空 | 必须等于 order_amount，退款后也不改变 |
| CANCELLED | 未支付可空；已有支付事实必须保留 | 必须空 | 必填 | 未支付为 0；已支付保留原全额金额，仍等于原 order_amount |

既有同一行时间约束保持：paid_at 不早于 ordered_at；completed_at 不早于 paid_at；cancelled_at 不早于 ordered_at，有支付事实时不早于 paid_at。是否允许从某状态迁移到另一状态仍需 Java 校验旧状态，CHECK 只能检查当前行。

**零金额订单可支付成功，且必须计入支付订单数。** order_amount = paid_amount = 0.00 且 paid_at 非空是有效支付事实，一单计一次，对实付销售额贡献为 0。不得使用 paid_amount > 0 识别已支付；仅有金额为 0 而 paid_at 为空，仍是未支付。

沿用待确认的迁移建议：CREATED → PAID → COMPLETED，CREATED → CANCELLED 或 PAID → CANCELLED，完成后退款只写 refund、不改为 CANCELLED。本轮不扩大确认范围。已经发生的支付事实必须保留，是本轮已确认规则；不能以状态迁移为由清空 paid_at 或减少 paid_amount。

### 6.5 全额支付规则（方案 A，已确认）

首版正式仅支持全额支付，不支持部分支付或分次收款。order_amount 是最终应付人民币金额快照，paid_amount 是原全额支付金额，均使用 DECIMAL(12,2)。退款仍写 refund，不覆盖原支付事实。v0.3 的 A/B 比较保留在历史修改记录中，方案 B 不再是本版候选。

| 约束 | 表达式 | 作用 |
|---|---|---|
| ck_orders_amount（保留） | order_amount >= 0 AND paid_amount >= 0 AND paid_amount <= order_amount | 保证金额基础范围 |
| ck_orders_paid_amount（保留） | paid_at IS NOT NULL OR paid_amount = 0 | 未支付订单实付金额必须为 0 |
| ck_orders_full_payment（新增） | paid_at IS NULL OR paid_amount = order_amount | 有支付事实时必须全额，包括支付后取消的订单 |

三个约束没有矛盾：paid_at 为空时，实付为 0，应付可为任意非负金额；paid_at 非空时，实付等于非负应付，必然满足上界。应付/实付均为 0 且支付时间有效也符合三项检查。应付 100.00、实付 40.00 且存在支付事实则必须被拒绝。

**Java 必须同步实施**：支付成功、订单正常写入、订单导入和历史数据写入均检查金额范围、支付时间和全额相等规则，使用 BigDecimal 按数值比较，不用浮点数处理金额。发现历史部分支付或时间缺失时报告并拒绝该笔不合法写入，不能补造时间或把实付改成应付以凑约束。

支付事实落定后，退款和已支付后取消都不得修改原 paid_amount、paid_at，也不得改动应付快照来规避相等规则。CHECK 无法阻止同时改写为另一组仍相等的金额，因此 Java 必须比较旧记录、限制更新字段并覆盖所有写入路径。若实际业务以后需要错账更正或部分收款，应另行确认方案；本轮不增加支付表、字段或依赖。

首版所有金额均为人民币元，Java 由十进制文本构造 BigDecimal，禁止通过 double/float 中转。外部金额原始输入最多两位小数，超过两位（含尾零）返回 400 PARAM_INVALID；必须先校验再补足两位表示，不得以 HALF_UP 把不合法输入改成合法金额，也不依赖 DECIMAL 隐式舍入。

内部计算保留所需精度，只在明确的计算边界使用 RoundingMode.HALF_UP，最终金额保留两位；例如内部结果 1.005 → 1.01、1.004 → 1.00，外部输入 1.005 则拒绝。每项计算在设计及验收中记录输入来源、计算公式、舍入发生位置与输出精度，不增加日志表或字段。落成订单/明细快照前的最终金额定标、聚合金额的最终返回/展示是适用边界，不能在每个无业务依据的中间步骤反复舍入。聚合和不得按单行 DECIMAL(12,2) 上限截断；退款继续保留原支付快照。此规则不确认 line_amount = unit_price × quantity 或 order_amount = 明细合计，不增加相等 CHECK；涉及未来优惠/分摊等新计算仍须另行确认业务公式和具体边界。

### 6.6 所有退款的时间、支付资格与金额规则（已确认）

| 规则 | 数据库能够保证的部分 | Java 必须保证的部分 |
|---|---|---|
| 退款引用同商家订单 | 现有 (merchant_id, order_id) 联合外键保证订单存在及商家一致 | 从可信上下文校验权限，不能只相信传入 ID |
| 所有退款记录基于已支付订单 | 外键不能检查 orders.paid_at | PROCESSING、FAILED、SUCCEEDED 均要求原订单 paid_at 非空；不简单要求当前状态等于 PAID |
| requested_at >= orders.paid_at | 跨表条件，不能写入普通 CHECK | 创建、历史导入、状态更新时均校验申请不早于支付，允许同一时刻 |
| 成功时间与状态匹配 | 保留 ck_refund_success：SUCCEEDED 时 succeeded_at 非空，其他状态为空 | 状态迁移合法，成功事实不能被随意撤销 |
| succeeded_at >= requested_at | 保留 ck_refund_time_order，仅引用本行；允许相等 | 成功时再次检查，写入前返回可读错误 |
| succeeded_at >= orders.paid_at | 不能在本表 CHECK 读取原订单 | 成功时仍显式校验不早于支付，尽管前两项有效时可推导成立 |
| 成功累计和处理中预留不得超额 | amount > 0 的 CHECK 仅保证单笔正金额 | 在锁单事务内统一检查成功累计、处理中预留和本次目标金额 |

MySQL CHECK 不允许通过子查询读取另一张表，因此订单支付事实及退款申请相对支付的时间只能由 Java 跨表校验。[官方约束说明](https://dev.mysql.com/doc/refman/8.0/en/create-table-check-constraints.html) 不增加触发器、不复制支付时间、不新增支付表或退款明细表。支付后 CANCELLED 和 COMPLETED 订单只要保留合法支付事实，也可以进入退款资格校验。

所有正常创建、历史导入和状态更新必须走相同的短事务协议：

1. Java 根据可信商家和 order_id 查询并锁定原订单，再检查/锁定目标退款记录；所有路径保持相同锁定顺序。原订单必须已存在，且 paid_at 非空。
2. 对所有目标状态校验 requested_at >= 原 paid_at；成功目标再检查 succeeded_at 非空、succeeded_at >= requested_at 及 succeeded_at >= 原 paid_at。非成功目标的 succeeded_at 必须为空。不以导入时间代替业务发生时间。
3. 在取得订单锁后读取该订单最新退款记录，不复用锁前或缓存中的汇总。设 S 为其他 SUCCEEDED 金额总和，P 为其他 PROCESSING 预留总和；对目标 PROCESSING 或 SUCCEEDED 记录检查 S + P + 本次 amount <= 原 paid_amount。FAILED 不占预留；转成功时本次金额只计一次，不能再把其旧 PROCESSING 金额重复相加。
4. 保证成功累计不超原实付，处理中预留也不能使未来退款超额；失败更新释放对应预留。同一退款号重复回写不新增一笔，也不重复增加金额；已存在目标从上述“其他记录”中排除后再计算其目标状态。
5. 全部校验与退款记录写入/更新在同一数据库事务内完成，失败则回滚。订单锁使同一订单退款写入串行校验，所有退款写入路径都必须遵守，不能仅在前端检查。
6. 不允许退款操作修改原订单 paid_amount 或 paid_at；如其他订单更新路径可能改变支付事实，也要沿用旧值校验，防止破坏已有关联退款。

成功累计与处理中预留检查继续沿用已确认要求，不影响失败记录保留其正金额作为失败事实。零金额支付订单虽然有支付事实，但本版退款 amount 必须大于 0，且可退款上限为 0，因此不能创建有效正金额的处理中/成功退款，不伪造零金额退款。

历史导入记录若无对应已支付订单、申请早于支付、成功早于申请/支付或金额超限，应报告并拒绝该笔写入，不能挪动时间、补造支付事实或调整原支付额。本节不新增 Agent 退款权限；数据库事务中不调用外部退款服务。

## 7. 完整建表 SQL

以下是供审核的 DDL，**本次未执行**。面向全新、由开发者选择的空数据库，按顺序创建 10 张表；不包含 DROP、真实连接信息、关闭外键检查或默认库选择。确认数据库设计和具体 MySQL 版本后，再在隔离测试库验证，不能直接粘贴到真实业务库。

未使用 IF NOT EXISTS，避免将已存在但结构不符的表误当成初始化成功。外键省略 ON DELETE/ON UPDATE，使用 InnoDB 默认限制行为。SQL 的时间默认值必须以服务端及执行连接会话为 UTC 作为前提；本轮不修改或执行 V001，不改实际时区配置。

v0.8 的有效表定义与 v0.7、现有 V001 相同，字段、索引、主外键和 CHECK 全部不变。以下仅更新规范性注释，V001 按本轮限制原样保留（其来源仍为 v0.7）；V001 内“舍入待确认”等旧注释仅代表历史状态，由本版规范取代，不代表当前规则。UTC 连接与映射、金额精度与 HALF_UP、BCrypt 校验属于环境/应用职责，不能声称 DDL 已实现这些保证。

```sql
-- 所有 DECIMAL(12,2) 金额均为人民币元（CNY）；不支持部分支付或多币种混算。
-- 外部金额最多两位；内部计算采用 HALF_UP，应用明确舍入边界，DDL 不代替输入校验。
-- DATETIME(3) 约定存 UTC；CURRENT_TIMESTAMP(3) 必须在 UTC 会话执行。
CREATE TABLE merchant (
    id BIGINT NOT NULL AUTO_INCREMENT,
    merchant_code VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    name VARCHAR(100) NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'ACTIVE',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_merchant_code (merchant_code),
    CONSTRAINT ck_merchant_status CHECK (status IN ('ACTIVE', 'DISABLED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE sys_user (
    id BIGINT NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT NULL,
    username VARCHAR(32) CHARACTER SET ascii COLLATE ascii_general_ci NOT NULL,
    password_hash VARCHAR(255) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    display_name VARCHAR(64) NOT NULL,
    role VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'MERCHANT_ADMIN',
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'ACTIVE',
    last_login_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_user_username (username),
    UNIQUE KEY uk_user_merchant_id (merchant_id, id),
    CONSTRAINT fk_user_merchant FOREIGN KEY (merchant_id) REFERENCES merchant (id),
    CONSTRAINT ck_user_role CHECK (
        (role = 'MERCHANT_ADMIN' AND merchant_id IS NOT NULL)
        OR (role = 'SYSTEM_ADMIN' AND merchant_id IS NULL)
    ),
    CONSTRAINT ck_user_status CHECK (status IN ('ACTIVE', 'DISABLED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE product (
    id BIGINT NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT NOT NULL,
    sku VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    name VARCHAR(128) NOT NULL,
    price DECIMAL(12,2) NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'ON_SALE',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_product_merchant_id (merchant_id, id),
    UNIQUE KEY uk_product_merchant_sku (merchant_id, sku),
    KEY idx_product_merchant_status (merchant_id, status, id),
    CONSTRAINT fk_product_merchant FOREIGN KEY (merchant_id) REFERENCES merchant (id),
    CONSTRAINT ck_product_price CHECK (price >= 0),
    CONSTRAINT ck_product_status CHECK (status IN ('ON_SALE', 'OFF_SHELF'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE orders (
    id BIGINT NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT NOT NULL,
    order_no VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'CREATED',
    order_amount DECIMAL(12,2) NOT NULL,
    paid_amount DECIMAL(12,2) NOT NULL DEFAULT 0.00,
    ordered_at DATETIME(3) NOT NULL,
    paid_at DATETIME(3) NULL,
    completed_at DATETIME(3) NULL,
    cancelled_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_orders_merchant_id (merchant_id, id),
    UNIQUE KEY uk_orders_merchant_no (merchant_id, order_no),
    KEY idx_orders_merchant_ordered (merchant_id, ordered_at, id),
    KEY idx_orders_merchant_paid (merchant_id, paid_at, id),
    CONSTRAINT fk_orders_merchant FOREIGN KEY (merchant_id) REFERENCES merchant (id),
    -- 保留数值范围及未支付约束，另由 ck_orders_full_payment 落实已确认的全额支付。
    CONSTRAINT ck_orders_amount CHECK (order_amount >= 0 AND paid_amount >= 0 AND paid_amount <= order_amount),
    CONSTRAINT ck_orders_status CHECK (status IN ('CREATED', 'PAID', 'COMPLETED', 'CANCELLED')),
    CONSTRAINT ck_orders_paid_amount CHECK (paid_at IS NOT NULL OR paid_amount = 0),
    CONSTRAINT ck_orders_full_payment CHECK (paid_at IS NULL OR paid_amount = order_amount),
    CONSTRAINT ck_orders_state_times CHECK (
        (status = 'CREATED' AND paid_at IS NULL AND completed_at IS NULL AND cancelled_at IS NULL)
        OR (status = 'PAID' AND paid_at IS NOT NULL AND completed_at IS NULL AND cancelled_at IS NULL)
        OR (status = 'COMPLETED' AND paid_at IS NOT NULL AND completed_at IS NOT NULL AND cancelled_at IS NULL)
        OR (status = 'CANCELLED' AND completed_at IS NULL AND cancelled_at IS NOT NULL)
    ),
    CONSTRAINT ck_orders_time_order CHECK (
        (paid_at IS NULL OR paid_at >= ordered_at)
        AND (completed_at IS NULL OR (paid_at IS NOT NULL AND completed_at >= paid_at))
        AND (cancelled_at IS NULL OR cancelled_at >= ordered_at)
        AND (cancelled_at IS NULL OR paid_at IS NULL OR cancelled_at >= paid_at)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE order_item (
    id BIGINT NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT NOT NULL,
    order_id BIGINT NOT NULL,
    line_no INT UNSIGNED NOT NULL,
    product_id BIGINT NOT NULL,
    product_name VARCHAR(128) NOT NULL,
    unit_price DECIMAL(12,2) NOT NULL,
    quantity INT UNSIGNED NOT NULL,
    line_amount DECIMAL(12,2) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_item_order_line (merchant_id, order_id, line_no),
    KEY idx_item_merchant_product (merchant_id, product_id),
    CONSTRAINT fk_item_order FOREIGN KEY (merchant_id, order_id) REFERENCES orders (merchant_id, id),
    CONSTRAINT fk_item_product FOREIGN KEY (merchant_id, product_id) REFERENCES product (merchant_id, id),
    CONSTRAINT ck_item_quantity CHECK (quantity > 0 AND line_no > 0),
    CONSTRAINT ck_item_amount CHECK (unit_price >= 0 AND line_amount >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE refund (
    id BIGINT NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT NOT NULL,
    order_id BIGINT NOT NULL,
    refund_no VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'PROCESSING',
    amount DECIMAL(12,2) NOT NULL,
    reason VARCHAR(500) NULL,
    failure_reason VARCHAR(500) NULL,
    requested_at DATETIME(3) NOT NULL,
    succeeded_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_refund_merchant_no (merchant_id, refund_no),
    KEY idx_refund_merchant_order (merchant_id, order_id),
    KEY idx_refund_merchant_success (merchant_id, status, succeeded_at, order_id),
    CONSTRAINT fk_refund_order FOREIGN KEY (merchant_id, order_id) REFERENCES orders (merchant_id, id),
    CONSTRAINT ck_refund_amount CHECK (amount > 0),
    CONSTRAINT ck_refund_status CHECK (status IN ('PROCESSING', 'SUCCEEDED', 'FAILED')),
    CONSTRAINT ck_refund_success CHECK (
        (status = 'SUCCEEDED' AND succeeded_at IS NOT NULL)
        OR (status <> 'SUCCEEDED' AND succeeded_at IS NULL)
    ),
    CONSTRAINT ck_refund_time_order CHECK (succeeded_at IS NULL OR succeeded_at >= requested_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE conversation (
    id BIGINT NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    title VARCHAR(200) NULL,
    next_message_seq BIGINT NOT NULL DEFAULT 1,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_conversation_owner_id (merchant_id, user_id, id),
    KEY idx_conversation_owner_updated (merchant_id, user_id, updated_at, id),
    CONSTRAINT fk_conversation_user FOREIGN KEY (merchant_id, user_id) REFERENCES sys_user (merchant_id, id),
    CONSTRAINT ck_conversation_seq CHECK (next_message_seq > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE agent_execution (
    id BIGINT NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    conversation_id BIGINT NOT NULL,
    client_request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'RUNNING',
    started_at DATETIME(3) NOT NULL,
    deadline_at DATETIME(3) NOT NULL,
    finished_at DATETIME(3) NULL,
    duration_ms BIGINT NULL,
    model_provider VARCHAR(64) NULL,
    model_name VARCHAR(128) NULL,
    prompt_tokens BIGINT NULL,
    completion_tokens BIGINT NULL,
    model_usage JSON NULL,
    tool_calls JSON NULL,
    resolved_context JSON NULL,
    error_code VARCHAR(64) NULL,
    error_message VARCHAR(500) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_execution_request (request_id),
    UNIQUE KEY uk_execution_client (merchant_id, user_id, conversation_id, client_request_id),
    UNIQUE KEY uk_execution_conversation_id (merchant_id, conversation_id, id),
    KEY idx_execution_conversation_status (merchant_id, conversation_id, status, id),
    KEY idx_execution_deadline (status, deadline_at),
    CONSTRAINT fk_execution_conversation FOREIGN KEY (merchant_id, user_id, conversation_id)
        REFERENCES conversation (merchant_id, user_id, id),
    CONSTRAINT ck_execution_status CHECK (status IN ('RUNNING', 'SUCCEEDED', 'PARTIAL', 'FAILED', 'INTERRUPTED')),
    CONSTRAINT ck_execution_finished CHECK (
        (status = 'RUNNING' AND finished_at IS NULL)
        OR (status <> 'RUNNING' AND finished_at IS NOT NULL)
    ),
    CONSTRAINT ck_execution_times CHECK (deadline_at > started_at AND (finished_at IS NULL OR finished_at >= started_at)),
    CONSTRAINT ck_execution_nonnegative CHECK (
        (duration_ms IS NULL OR duration_ms >= 0)
        AND (prompt_tokens IS NULL OR prompt_tokens >= 0)
        AND (completion_tokens IS NULL OR completion_tokens >= 0)
    ),
    CONSTRAINT ck_execution_usage CHECK (model_usage IS NULL OR JSON_TYPE(model_usage) = 'ARRAY'),
    CONSTRAINT ck_execution_tools CHECK (tool_calls IS NULL OR JSON_TYPE(tool_calls) = 'ARRAY'),
    CONSTRAINT ck_execution_context CHECK (resolved_context IS NULL OR JSON_TYPE(resolved_context) = 'OBJECT')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE chat_message (
    id BIGINT NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT NOT NULL,
    conversation_id BIGINT NOT NULL,
    execution_id BIGINT NOT NULL,
    seq_no BIGINT NOT NULL,
    role VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    content MEDIUMTEXT NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'COMPLETE',
    sources JSON NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_message_conversation_seq (merchant_id, conversation_id, seq_no),
    UNIQUE KEY uk_message_execution_role (execution_id, role),
    KEY idx_message_execution (merchant_id, conversation_id, execution_id),
    CONSTRAINT fk_message_execution FOREIGN KEY (merchant_id, conversation_id, execution_id)
        REFERENCES agent_execution (merchant_id, conversation_id, id),
    CONSTRAINT ck_message_seq CHECK (seq_no > 0),
    CONSTRAINT ck_message_role CHECK (role IN ('USER', 'ASSISTANT')),
    CONSTRAINT ck_message_status CHECK (status IN ('COMPLETE', 'PARTIAL')),
    CONSTRAINT ck_message_user CHECK (role <> 'USER' OR (status = 'COMPLETE' AND sources IS NULL)),
    CONSTRAINT ck_message_sources CHECK (sources IS NULL OR JSON_TYPE(sources) = 'ARRAY')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE knowledge_document (
    id BIGINT NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT NOT NULL,
    uploaded_by BIGINT NOT NULL,
    original_filename VARCHAR(255) NOT NULL,
    file_type VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    storage_key VARCHAR(255) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    file_size BIGINT NOT NULL,
    content_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    index_status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'PROCESSING',
    index_attempt INT UNSIGNED NOT NULL DEFAULT 1,
    index_started_at DATETIME(3) NOT NULL,
    index_deadline_at DATETIME(3) NOT NULL,
    index_finished_at DATETIME(3) NULL,
    chunk_count INT UNSIGNED NULL,
    embedding_provider VARCHAR(64) NULL,
    embedding_model VARCHAR(128) NULL,
    embedding_dimension INT UNSIGNED NULL,
    milvus_collection VARCHAR(128) NULL,
    chunking_config JSON NULL,
    error_code VARCHAR(64) NULL,
    error_message VARCHAR(500) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_document_storage (storage_key),
    KEY idx_document_uploader (merchant_id, uploaded_by),
    KEY idx_document_merchant_created (merchant_id, created_at, id),
    KEY idx_document_deadline (index_status, index_deadline_at),
    CONSTRAINT fk_document_user FOREIGN KEY (merchant_id, uploaded_by) REFERENCES sys_user (merchant_id, id),
    CONSTRAINT ck_document_type CHECK (file_type IN ('PDF', 'MARKDOWN')),
    CONSTRAINT ck_document_size CHECK (file_size > 0),
    CONSTRAINT ck_document_status CHECK (index_status IN ('PROCESSING', 'READY', 'FAILED')),
    CONSTRAINT ck_document_attempt CHECK (index_attempt > 0),
    CONSTRAINT ck_document_finished CHECK (
        (index_status = 'PROCESSING' AND index_finished_at IS NULL)
        OR (index_status <> 'PROCESSING' AND index_finished_at IS NOT NULL)
    ),
    CONSTRAINT ck_document_times CHECK (
        index_deadline_at > index_started_at
        AND (index_finished_at IS NULL OR index_finished_at >= index_started_at)
    ),
    CONSTRAINT ck_document_chunk_config CHECK (chunking_config IS NULL OR JSON_TYPE(chunking_config) = 'OBJECT'),
    CONSTRAINT ck_document_ready CHECK (
        index_status <> 'READY' OR (
            chunk_count IS NOT NULL AND chunk_count > 0
            AND embedding_provider IS NOT NULL AND embedding_model IS NOT NULL
            AND embedding_dimension IS NOT NULL AND embedding_dimension > 0
            AND milvus_collection IS NOT NULL AND chunking_config IS NOT NULL
        )
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
```

## 8. 经营统计：已确认规则与待确认口径

### 8.1 已确认且必须落实

- 以 paid_at 是否存在判断支付事实，禁止以 paid_amount > 0 判断。已支付订单金额等于 order_amount，退款及支付后取消不改写原支付金额或时间。
- 零金额支付成功订单计入支付订单数，一单计一次，对实付销售额贡献为 0；paid_at 为空的零金额订单仍未支付，不混入支付订单数。
- 所有金额指标单位均为人民币元（CNY），使用 DECIMAL(12,2) 对应的精确金额，不混算其他币种，不把金额转为 FLOAT/DOUBLE。
- UTC 存储/连接、API 时间点 UTC Z 与 Asia/Shanghai 展示已确认；金额使用 BigDecimal，内部需要舍入时 HALF_UP、最终两位，外部超过两位拒绝。V09～V11 的窗口和归期已在后续开发阶段单独确认，比例等扩展指标仍待确认。

### 8.2 已确认的 V09～V11 统计口径（2026-11-08 补记）

以下原候选方案已由开发者在 V09、V10、V11 任务中分别正式确认；仅更新政策状态，不修改本版表结构、约束或退款写入规则。公开接口的完整契约见 API.md，内部 Agent 工具本轮不实现。

| 指标/规则 | 已确认规则 | 理由与已确认边界 |
|---|---|---|
| 最近七天 | 最近七个完整 Asia/Shanghai 自然日，不含今天，区间为 [今天零点减7天, 今天零点) | 默认读取一次 Clock 锚点；显式成对区间、毫秒精度、366 天和绝对日期范围复用 StatisticsQuery |
| 实付销售额 | PAID_AT_GROSS：当前商家、paid_at 在区间内的订单 SUM(paid_amount) | 保留退款前原支付额，不按当前状态排除已支付后取消订单，金额为 CNY |
| 支付订单数 | 对同一支付区间集合 COUNT(*) | 零金额成功订单计入，一单一次，不要求 paid_amount > 0 |
| 商品销量 | PAID_AT_GROSS_QUANTITY：同支付区间订单明细按 product_id 求 SUM(quantity) | 支付后取消保留原件数、退款不扣减；当前商品名、下架保留、稳定排序/连续 rank 见 V10 |
| 退款金额 | SUCCEEDED_AT：当前商家、status=SUCCEEDED、succeeded_at 在 [start,end) 的 refund SUM(amount) | 包括前期支付及支付后取消订单的本期成功退款，不 JOIN orders/明细，不限制 paid_at，不回写支付事实 |
| 退款笔数 | 对上述成功退款集合 COUNT(*) | 同单两次成功退款计两笔，PROCESSING/FAILED 不计入 |
| 退款订单数 | 对同一成功退款集合 COUNT(DISTINCT order_id) | 在整个区间去重，同订单跨日多笔仍只计一个订单 |

所有查询绑定可信 merchant_id。V11 一次 refund 聚合 SELECT，无 GROUP BY，不对金额 DISTINCT；BigDecimal 精确金额、BigInteger 计数，输出两位金额字符串和整数计数字符串。has_data=refund_count>0；空集合返回金额 "0.00"、两项计数 "0"、has_data=false，故障不伪装成零。CHECK(amount>0) 保持，禁止零金额真实退款。

窗口演示：锚定时刻为 2026-11-05 10:00（Asia/Shanghai），默认最近七天为 [2026-10-29 00:00, 2026-11-05 00:00)，转换为 [2026-10-28T16:00:00.000Z, 2026-11-04T16:00:00.000Z)。明确指定其他范围时使用并展示实际区间。

延续待确认的配套建议：

- 已确认不把本期销售额减本期退款称作订单净收入，退款可能来自更早订单；其他差值展示不在本轮范围。
- “下单数”若单独展示，按 ordered_at 并明确标签；经营概览建议配对实付销售额与支付订单数，避免混用分母。
- 商品金额如展示，使用历史 line_amount 并说明无法分摊的订单级优惠/费用；不能用当前价格重算，不能伪造商品净销量。
- 查询成功为空返回零、失败不伪装零已经确认；退款率暂不计算，比较区间、比例及其舍入规则待确认。
- 金额需要舍入时使用 HALF_UP，最终两位；退款率等比例的公式、展示精度和舍入边界仍待相应指标设计，不能把金额精度规则直接套用为百分比业务规则。

V09～V11 分别聚合订单、明细与退款，防止 JOIN 使金额乘倍；只读 RR/REQUIRES_NEW 事务及查询预算 5 秒，超时 504 TOOL_TIMEOUT。不据此授权退款写入、新指标或内部工具开发。

## 9. 初始化测试数据与预期结果

本次不生成或执行 INSERT，不创建真实账号；以下是静态设计的未来验收计划，不是运行结果。金额均为人民币元（CNY），业务快照样本保持两位，外部超精度拒绝与内部 HALF_UP 的专项样本分开验证。仅在另行允许后，才在隔离测试库执行 DDL 和数据验证。

### 9.1 初始化顺序

merchant → sys_user / product → orders → order_item / refund → conversation → agent_execution → chat_message；knowledge_document 在商家和用户存在后写入。执行记录先于消息插入，避免循环外键；退款写入/历史导入必须经 Java 锁单校验，不能只靠样本 INSERT 声称验证了跨表规则。密码由 BCryptPasswordEncoder 以 strength=12 自动随机盐生成完整哈希，不手工编造明文或固定盐；所有连接会话须为 UTC。

### 9.2 保留原设计的覆盖范围

| 场景 | 样本与后续预期 |
|---|---|
| 商家与用户隔离 | A/B 商家及 A 内两个用户；跨商家明细、退款引用被外键拒绝，同商家不同用户会话访问由 Java 拒绝 |
| 商品与订单历史 | 修改商品当前名称/价格，旧订单名称、单价、行金额快照保持；所有金额按 CNY 理解 |
| 状态与时间 | 覆盖 CREATED/PAID/COMPLETED/CANCELLED，检查既有时间组合；完整迁移语义仍待确认 |
| UTC 与展示 | Asia/Shanghai 的 2026-11-05 10:00:00.123 对应 UTC/数据库 2026-11-05 02:00:00.123；API 输出 2026-11-05T02:00:00.123Z，前端恢复上海 10:00；改变 OS 默认时区不改变同一 Instant 的读写结果；验证新建/重连/维护会话及 CURRENT_TIMESTAMP(3) 均为 UTC，DATETIME 不自行转换 |
| 时间边界 | 起点、终点、午夜、空区间按已冻结时区评估；V09～V11 按后续单独确认的默认窗口和各自归期验证，不扩大到其他指标 |
| 外部金额与内部舍入 | 外部 1、1.2、1.23 合法并最终表示两位，1.234/1.230 拒绝且不写入；内部 1.005 → 1.01、1.004 → 1.00，记录舍入边界；保留原快照、金额范围/零金额及退款上限规则 |
| BCrypt 与输入字节 | 同一密码两次 encode 的哈希因随机盐不同，均可 matches；错误密码不匹配，成本为 12，仅存完整哈希；72 ASCII 字节可用、73 拒绝，“密”重复 24 次为 72 UTF-8 字节可用、25 次为 75 字节拒绝；创建和登录均先校验，不截断且不暴露输入/哈希 |
| 多轮与执行 | 三轮追问、重复请求、同会话并发和 PARTIAL/FAILED/INTERRUPTED，按原有设计检查去重、顺序和失败事实 |
| 文档与用量 | milvus_collection 字段/READY 配置、旧尝试回写、Token 未知为 NULL；Milvus 每次 search/query/delete 含可信商家标量表达式，清理叠加文档；索引加载、读写/删除可见性及来源校验均需实际验证 |
| Long 与 INT UNSIGNED 映射 | 方案尚待确认；保留越界、负 ID、JavaScript 大整数、负用量等未来验证样本，不宣称映射已获批准 |
| username 与登录 | 4/32 长度边界、合法 ASCII/单个符号通过并转小写；3/33、首尾符号、连续/混合符号、中文/空白/Unicode 原样拒绝，不能 trim。跨商家 ADMIN/admin、并发重名及停用占名拒绝创建；非法格式登录 400 PARAM_INVALID，合法格式认证拒绝 401 LOGIN_FAILED。此为后续业务预期，本轮仅做规则样本静态核对 |
| 版本与持久化 | MySQL 8.0.16+ 约束能力和具体镜像待核实；Milvus 服务端版本已锁定 2.6.9，实际连接/认证/依赖与持久化布局仍待核实；文档样本不代替真实检索、恢复或引擎验证 |

### 9.3 已确认支付/退款规则的专项样本

“数据库拒绝”指按本版有效 DDL 推导的后续预期；“Java 拒绝”指必须在未来业务层实现并测试，纯 DDL 不足以保证。下列金额均为人民币元。

| 场景 | 样本 | 预期与责任方 |
|---|---|---|
| 未支付 | 应付 100.00、实付 0.00、paid_at 为空，CREATED | 满足三项金额 CHECK；不计支付订单数 |
| 正常全额支付 | 应付/实付均 100.00，paid_at 有效，PAID | 满足三项金额 CHECK；计一单，其余状态时间仍须合法 |
| 部分支付 | 应付 100.00、实付 40.00，paid_at 有效，PAID | 新 ck_orders_full_payment 拒绝；Java 支付、订单导入和历史写入也必须拒绝 |
| 超付或无支付时间却有金额 | 应付 100.00、实付 110.00；或 paid_at 为空但实付 10.00 | 保留的金额上界或未支付金额 CHECK 拒绝 |
| 零金额成功 | 应付/实付均 0.00、paid_at 有效，PAID | 全额支付 CHECK 允许；必须计一单，实付销售额贡献 0，不使用实付大于零过滤 |
| 零金额未支付 | 应付/实付均 0.00、paid_at 为空，CREATED | 金额检查允许，但没有支付事实，不计支付订单数 |
| 支付后取消或退款 | 原应付/实付 100.00，有 paid_at；取消或成功退款 | 原 paid_amount 与 paid_at 不变；改成实付 0、保留 paid_at 时 CHECK 拒绝；若代码同时清空支付事实，Java 必须拒绝，不能依赖 CHECK 保存历史 |
| 申请早于支付 | 原 paid_at 为 10:00，requested_at 为 09:59，目标分别为 PROCESSING、FAILED、SUCCEEDED | 所有目标均由 Java 拒绝，成功时间在支付后也不能挽救过早申请；本行 CHECK 不能完成跨表检查 |
| 原订单未支付 | 原 paid_at 为空，退款本行时间合法，目标分别为 PROCESSING、FAILED、SUCCEEDED | 所有目标均由 Java 拒绝，不限成功状态，不补造支付时间 |
| 成功早于申请 | 原 paid_at 为 10:00，requested_at 为 10:05、succeeded_at 为 10:04，SUCCEEDED | ck_refund_time_order 拒绝；Java 成功更新也再次检查并拒绝 |
| 成功早于支付 | 原 paid_at 为 10:00，requested_at 为 10:00、succeeded_at 为 09:59 | Java 的申请/支付成功下界检查拒绝；本例同时违反本行成功不早于申请 CHECK |
| 同时刻合法退款 | 原 paid_at、requested_at、succeeded_at 均为同日 10:00，正金额且容量充足 | 时间允许相等；数据库本行与 Java 跨表检查均应允许 |
| 非成功却有成功时间 | PROCESSING/FAILED 的 succeeded_at 非空 | 原 ck_refund_success 拒绝；Java 写入前也校验 |
| 完成/支付后取消订单退款 | 保留 paid_at，申请及成功时间合法，容量充足 | 不因当前订单状态不是 PAID 就拒绝；仍按支付事实、权限、金额校验 |
| 零金额订单的正金额退款 | 原实付 0.00，尝试正金额 PROCESSING/SUCCEEDED；或退款 amount 为 0 | 前者 Java 因预留/成功累计超过 0 拒绝，后者 amount > 0 的 CHECK 拒绝；不新增零金额退款能力 |
| 预留与并发 | 原实付 100.00、已成功 70.00，两个并发退款请求各 20.00 | 锁单后最多接纳一个；另一笔因成功额加预留加本次金额为 110.00 被 Java 拒绝 |
| 转成功与重复回写 | 原实付 100.00，其他成功 70.00，目标 PROCESSING 20.00 转 SUCCEEDED，随后同号重复回写 | 目标原预留排除后只加一次，成功累计 90.00；同号不新增记录、不重复增加统计 |
| 旧数据修正绕过 | 历史部分支付，或退款申请早于原支付 | 正常创建、历史导入、状态更新都拒绝相应非法写入；不能修改金额/时间凑规则 |

退款同一订单的锁定、最新累计读取、目标排除和失败释放预留，要通过后续 Java 并发测试验证；本次没有业务代码或数据库执行结果。

### 9.4 CNY 基准样本与零金额计数预期

同一商家下准备 O1/O2/O3，三单均为 PAID、completed_at 与 cancelled_at 为空。O1 明细为 P1 两件（单价 30.00、行金额 60.00）和 P2 一件（40.00）；O2 为 P1 一件（50.00）；O3 为零价商品 P3 一件（单价/行金额 0.00）。每单至少一条明细，快照金额均为 CNY。不同订单中同商品的历史成交单价可以不同。

以下虚构日期按已确认 Asia/Shanghai 展示，实际写入必须先转为 UTC（下表时间减 8 小时），API 再以 UTC Z 输出；不能把展示时间原样写入 DATETIME 或用导入时间替换业务时间。V09～V11 的统计窗口及归期已在后续开发阶段分别确认，以下样本仍是静态手算说明。

| 记录 | 下单/申请时间 | 支付/成功时间 | 人民币金额与状态 |
|---|---|---|---|
| O1 | ordered_at = 2026-10-30 09:55:00 | paid_at = 2026-10-30 10:00:00 | 应付/实付 100.00，PAID |
| O2 | ordered_at = 2026-11-01 11:55:00 | paid_at = 2026-11-01 12:00:00 | 应付/实付 50.00，PAID |
| O3 | ordered_at = 2026-11-02 11:55:00 | paid_at = 2026-11-02 12:00:00 | 应付/实付 0.00，PAID |
| R1，关联 O1 | requested_at = 2026-10-30 10:05:00 | succeeded_at = 2026-10-30 10:06:00 | 20.00，SUCCEEDED |
| R2，关联 O1 | requested_at = 2026-10-31 09:00:00 | succeeded_at = 2026-10-31 09:01:00 | 10.00，SUCCEEDED |
| R3，关联 O1 | requested_at = 2026-10-31 10:00:00 | succeeded_at = NULL | 5.00，FAILED |

按已确认支付规则，三张订单都通过全额相等条件，其中 O3 必须计入支付订单数。按第 8.2 节已确认口径，并用业务区间 [2026-10-29 00:00, 2026-11-05 00:00) 聚合，则手算预期为：

- 实付销售额 150.00 元（CNY），支付订单数 **3**，不是 2；其中 O3 贡献金额 0、订单数 1。
- 商品原成交件数口径下，P1 为 3 件、P2 为 1 件、P3 为 1 件；退款不扣减件数。
- SUCCEEDED_AT 口径下，成功退款额 30.00 元（CNY）、退款笔数 2、退款订单数 1，has_data=true；失败退款 5.00 不纳入统计。
- 退款后 O1.paid_amount 仍为 100.00，paid_at 仍为原支付成功时间。边界反例另用独立样本，不混入本基准求和。

上述是静态手算预期，不是已执行的统计结果；当前统计口径的确认来自开发者任务授权，不来自样本可计算；其他聚合方式不自动批准。READY 文档样本仍需实际文件和向量索引，不能仅伪造 MySQL 状态声称 RAG 验证完成。

## 10. 静态检查、剩余待确认事项与后续阶段

### 10.1 本轮检查范围

v0.8 的有效 DDL 与 V001 保持相同，10 表、122 字段、10 外键、38 CHECK、16 个唯一索引及 13 个普通索引不变，文档只更新规范注释。核对六份文档中的 UTC/Asia/Shanghai、HALF_UP/外部精度、BCrypt strength=12/72 字节及剩余待确认项；时间、舍入、字节边界样本只做静态核对，不代表已运行 Java、BCrypt 或 MySQL。

本轮只同步 AGENTS、README、需求、数据库、API 和架构六份文档；V001、Java/Python、依赖和部署配置均不变。没有连接数据库、执行 SQL 或实现/运行登录；历史代码测试不用于本轮结果，规则样本验证不等于应用集成验证。

### 10.2 已确认规则，不再重复请求批准

全额支付、所有退款的支付资格与申请/成功时间、零金额支付计数以及 CNY 已确认，按 6.5、6.6 和 8.1 落实。Java 跨表、跨行与历史保护职责已经明确，后续必须实现并验证，不能当成纯 DDL 已保证。

本版第 3.2 节的用户名字符范围、4～32 长度、完整正则、禁止自动修正和 Locale.ROOT 小写已冻结；原全局唯一、停用占名、登录/身份来源及安全哈希原则继续有效，不再重复请求批准。

本次另行正式冻结 UTC 存储/连接与 Asia/Shanghai 展示、BigDecimal/HALF_UP 与外部最多两位、BCryptPasswordEncoder strength=12/自动盐/matches/72 UTF-8 字节；这些不再列为待确认，具体接入实现尚未完成。

### 10.3 尚待确认的设计事项与待实施验证

1. UTC 映射、连接池新建/重连与维护连接的配置实施及往返测试；规范已冻结，待完成落地验证，不重新选择时区。
2. V09～V11 默认七个完整上海自然日、不含今天、左闭右开及原时间校验均已确认，内部工具其他协议仍按原审核状态。
3. V09 PAID_AT_GROSS、V10 PAID_AT_GROSS_QUANTITY、V11 SUCCEEDED_AT 和三项退款指标均已确认；比较区间、下单数和比例等扩展统计仍待确认。
4. BCrypt 算法/组件与初始成本 12 已冻结；spring-security-crypto 的 Boot 兼容依赖接入、实际耗时与账号准备流程尚未实施，后续成本调整须审核。未来公开注册/创建接口及重复用户名响应码另行设计，不在本轮增加。
5. 有符号 BIGINT ↔ Java Long、剩余 INT UNSIGNED 映射 Long，以及跨前后端/双后端 ID 字符串表示。
6. 未来新增金额公式的具体舍入边界及比例类指标的展示精度；CNY、BigDecimal、外部精度校验与内部 HALF_UP/两位金额已冻结，不重开选择。
7. 对话、Agent 执行记录、工具明细和上传原文件的保留周期与未来清理方式。
8. MySQL 具体补丁版本及固定 Docker 镜像标签；CHECK 实际执行需要 MySQL 8.x 且不低于 8.0.16，最低能力要求不能用待选版本绕过。
9. Milvus 服务端 2.6.9、Docker Standalone 已确认；待确认的是 PyMilvus/适配包版本、实际地址/认证、collection Schema 字节上限、索引/度量/加载与一致性参数，以及是否启用 Partition Key 优化。每次检索的可信商家标量过滤是强制要求，不是可选优化。
10. 原有完整订单状态迁移与完成/取消语义仍保留待确认，除本轮明确确认的全额支付与支付后取消保留事实外，不扩大确认范围。

### 10.4 是否进入 API 设计

v0.8 当时仅同步技术规范。2026-11-08 补记仅修正 V09～V11 已确认的窗口/归期等政策状态；不改本文 DDL 或 V001，不执行初始化。其他 ID、保留周期及扩展统计事项保持；实际业务实现和测试另见 backend-java/README.md。

本轮完成后停止等待人工审核；只同步六份文档，不修改 V001、业务代码或依赖，不操作数据库或虚拟机。

## 11. 官方语法参考

- [MySQL 8.0 CHECK 约束](https://dev.mysql.com/doc/refman/8.0/en/create-table-check-constraints.html)：8.0.16 起实际执行 CHECK；NULL/UNKNOWN 语义需要显式处理；不能使用子查询做跨行约束。
- [MySQL 8.0 外键](https://dev.mysql.com/doc/refman/8.0/en/create-table-foreign-keys.html)：父子键需匹配并有索引；InnoDB 默认限制存在引用的删除/更新。
- [MySQL 日期时间类型](https://dev.mysql.com/doc/refman/8.0/en/datetime.html)：DATETIME 与 TIMESTAMP 的时区处理不同，不能假设 DATETIME 自动转 UTC。
- [MySQL 服务端及会话时区](https://dev.mysql.com/doc/refman/8.0/en/time-zone-support.html)、[Connector/J 时间处理](https://dev.mysql.com/doc/connector-j/en/connector-j-connp-props-datetime-types-processing.html)：UTC 默认时间值需要真实 UTC 会话；仅设置驱动连接时区不等同于设置会话。
- [BigDecimal](https://docs.oracle.com/en/java/javase/17/docs/api/java.base/java/math/BigDecimal.html)、[HALF_UP](https://docs.oracle.com/en/java/javase/17/docs/api/java.base/java/math/RoundingMode.html#HALF_UP)：用于内部精确计算和明确边界上的定标，不替代外部输入校验。
- [BCryptPasswordEncoder](https://docs.spring.io/spring-security/reference/api/java/org/springframework/security/crypto/bcrypt/BCryptPasswordEncoder.html)：显式成本 12、自动盐及 matches 的项目规范见 3.2；72 UTF-8 字节上限须应用层先校验。
- [MySQL 联合索引](https://dev.mysql.com/doc/refman/8.0/en/multiple-column-indexes.html)：联合索引的左前缀使用原则。最终索引效果需实际数据和查询计划验证。
- [Connector/J 类型映射](https://dev.mysql.com/doc/connector-j/en/connector-j-reference-type-conversions.html)：有符号 BIGINT 与 Java Long 匹配；BIGINT UNSIGNED 的通用对象映射为 BigInteger，INT UNSIGNED 为 Long。
- [Milvus 2.6 标准过滤](https://milvus.io/docs/v2.6.x/filtered-search.md)、[多租户](https://milvus.io/docs/v2.6.x/multi_tenancy.md)、[一致性](https://milvus.io/docs/v2.6.x/consistency.md)：显式标量条件、分区边界与数据可见性；不使用其他厂商元数据过滤语法。

## 12. 修改记录与原因

以下历史条目保留各版本当时的确认状态；登录规则见 v0.6、用户名规范见 v0.7，时区/金额舍入/密码哈希的旧待确认描述由 v0.8 的本次冻结取代。支付退款沿用 v0.4，向量设计沿用 v0.5，历史检查不代表本轮运行验证。

### v0.9：V15-A 执行来源与事务基础（2026-11-09）

| 修改 | 原因 |
|---|---|
| V002 单独增加 execution_source VARCHAR(32) NULL DEFAULT NULL，目标总列数 123 | 持久化识别 CHAT_API；保护 NULL 历史/人工记录，V001 原样保留且不回填 |
| 补充字段字典、目标 ER、迁移顺序及失败/回退方案 | 区分初始 122 列 DDL 和增量目标，避免误称数据库已经迁移 |
| 明确会话行锁、原文幂等、序号及结束事务 | 防止重复消息、并发 RUNNING、恢复回滚和终态覆盖；复用现有唯一键 |
| Grant 210 秒、原登录绑定、180 秒 deadline、默认关闭恢复 | Redis 不能替代数据库业务状态；不自动触碰历史记录，不伪造耗时 |
| 增加迁移前置与回归说明 | 测试库已应用 V002，业务库未迁移；真实测试须逐次校验专用目标，不降低 Schema 断言 |

### v0.8：时区、金额舍入与密码哈希规范冻结版

| 本轮修改 | 原因与边界 |
|---|---|
| 全部 DATETIME(3) UTC 语义、服务端/会话 UTC、Instant/带时区 datetime、API Z 及上海展示 | 防止默认时区、DATETIME 无时区及默认时间值造成误读；不修改 V001 或实际配置 |
| BigDecimal、外部最多两位拒绝超限、内部 HALF_UP/最终两位与计算边界 | 区分输入校验和内部计算，保留快照、不新增明细/订单相等约束 |
| BCryptPasswordEncoder、初始成本 12、自动盐、matches 与原始密码 72 UTF-8 字节限制 | 复用安全组件且拒绝截断，现有 password_hash 足够；不新增字段或接入依赖 |
| 更新统计说明、测试预期和确认清单 | 时区冻结不等于窗口/归期获批，技术实施与业务待确认分开；原 10 表/122 字段及所有约束不变 |

### v0.7：用户名规范冻结版

| 本轮修改 | 原因与边界 |
|---|---|
| username 字典、ER、DDL 与 V001 统一为 32 位 ASCII / ascii_general_ci，保留原全局唯一键 | 开发者正式确认的新列定义；只改一个字段声明，不增字段/表/索引/CHECK |
| 固定完整正则与 4～32 长度，先校验原始输入再用 Locale.ROOT 转小写，禁止 trim 等修正 | 创建/初始化/导入与登录共用规则，非法参数 400，合法参数认证拒绝仍按原 401，不修改密码语义 |
| 更新唯一性并发保护、注册/创建范围、测试预期和待确认清单 | 不新增公开注册接口或错误码，重复用户名写入协议留待相关接口设计；时区/舍入等原状态保持 |

### v0.6：登录与用户名规则冻结版

| 本轮修改 | 原因与边界 |
|---|---|
| 将全平台唯一、用户名/密码登录、大小写不敏感、停用占名、安全哈希、数据库身份来源与统一认证拒绝提示标为已确认 | 开发者正式冻结方案 A；商家管理员关联商家，系统管理员继续按既有 CHECK 使用 NULL |
| 去除用户名全局唯一待确认标记，将 ASCII/trim/统一小写等明确为未批准候选 | 大小写不敏感不等于已确定字符范围或存储规范化；保留重音等价的现有排序规则说明 |
| 核对原唯一索引和角色 CHECK，更新测试预期及待确认清单 | DDL、V001 均不变，10 表/122 字段及业务约束保持；不执行 SQL、不实现登录 |

### v0.5：Milvus 技术基线修订版

| 本轮修改 | 原因与边界 |
|---|---|
| 将唯一向量服务及环境统一为 Milvus 2.6.9 / Ubuntu Docker / milvus-standalone | 开发者最终技术决策，保留 Java 管 MySQL/Redis、Python 管向量服务 |
| 字段字典、ER、文档内 DDL 和 READY CHECK 统一为 milvus_collection | 仅重命名一个既有字段，保留 10 表/122 字段、类型、索引和全部业务约束，不执行迁移 |
| 重写第 4.1 节：显式标量字段、ANN 前过滤、双条件清理、主键与 upsert、一致性和加载核验 | 使用 Milvus 2.6.9 能力；Partition Key/Isolation 为可选优化，不能当作授权机制；参数仍待审核 |
| 更新测试、待确认项和引用，并区分历史检查与本轮检查 | 不假定现有虚拟机连接/存储布局、不伪造 RAG 或 MySQL 验证；其他业务政策保持原确认状态 |

### 12.1 v0.4：已确认业务规则修订版

| 本轮修改 | 原因与边界 |
|---|---|
| 方案 A 正式落地，新增 ck_orders_full_payment，保留原金额上下界和未支付金额检查 | 支付成功实付必须等于应付；条件覆盖支付后取消，零金额也可成立。同步字段、ER、DDL 与 Java 全路径校验说明 |
| 所有退款记录必须关联已支付订单，申请不早于支付；成功时再检查两项时间下界与容量 | 创建、历史导入及状态更新均锁定原订单，统一检查成功累计和处理中预留；普通 CHECK 不跨表，不增触发器、支付表或复制字段 |
| 明确退款/已支付后取消不得改原 paid_amount、paid_at | 同行 CHECK 不保存历史事实，Java 必须比较旧记录、防止更新绕过；本轮不生成实现代码 |
| 零金额支付成功可用且计数，新增 O3 零价订单与明细样本 | 三单样本金额仍为 150.00 元、支付订单数变为 3；零金额未支付不计数，正金额退款仍受原实付上限约束 |
| 所有金额说明和 SQL 注释统一为人民币元（CNY），保留 DECIMAL(12,2) | 不增加 currency 字段、不混算币种；舍入规则仍待确认，不自行规定转换方式 |
| 分开列明四项正式规则与其他待确认方案，更新统计与测试预期 | 时区、窗口、其他指标、用户名、整数映射、保留周期与具体版本没有因本轮而获批准；架构边界和商家过滤保持 |
| 更新静态检查范围、审核事项与阶段建议，保留全部历史记录 | 只修改 DATABASE.md，10 表/122 字段及原索引不变，不执行 SQL，不进入 API 开发 |

### 12.2 v0.3 草案：支付与退款专项复核

| 本轮修改 | 原因与边界 |
|---|---|
| 比较 A 全额与 B 部分支付，推荐 A 并标记待确认；同步 order_amount、paid_amount、paid_at 和状态矩阵说明 | 当前需求没有部分/分次收款；单个金额与时间无法保留多笔收款归期。不新增字段表，不提前把推荐写成全额相等约束 |
| 完整 DDL 为订单基础金额检查加注释，保持原表达式 | 明确 `<=` 只是草案数值边界，不是批准 B；A 确认后才加候选相等规则 |
| 新增 ck_refund_time_order，更新 requested_at、succeeded_at 与 order_id 说明 | 同一行成功时间不能早于申请；NULL 与原退款状态约束配合，允许时间相等 |
| 明确 Java 对成功退款的已支付、跨表时间与累计金额事务校验，以及导入/状态回写入口 | 联合外键不证明订单已支付，CHECK 不读取另一表；避免导入绕过、并发超退、目标记录重复累计，不引入触发器 |
| 更新测试建议、按 A 构造的演示样本与手算统计预期 | 区分数据库拒绝、Java 拒绝及依赖确认的预期；验证退款前原支付金额保持不变，不虚构已运行结果 |
| 更新统计适用前提、检查范围、版本号及最后确认清单 | 让支付决策与后续统计一致；保留原 10 表、字段、索引与架构，尚未确认的规则继续显式待定 |

### 12.3 v0.2：第二轮技术复核

| 本轮修改 | 原因与边界 |
|---|---|
| 全部 BIGINT 改为有符号，字段说明与完整 DDL 同步；补充 Java、Python、前端和当时向量服务的 ID 表示 | 避免超过 Java Long 范围；主外键类型一致，不加字段；保留 INT UNSIGNED 并明确 Long 映射 |
| 增加执行耗时与 Token 可空非负 CHECK | 去掉 UNSIGNED 后补回计数语义，未知值仍允许 NULL；文件大小和序号已有正数约束 |
| 补充当时向量服务的多租户操作规则与负例检查 | 当时采用共享集合和厂商元数据过滤；该专有方案已由 v0.5 的 Milvus 标量过滤重写，历史检查不能作为本产品验证 |
| 以状态时间矩阵、支付金额关联和时间先后 CHECK 替换原不完整订单约束 | 阻止状态与完成/取消时间矛盾及时间倒置，不增加字段或状态；历史迁移仍交 Java 校验 |
| 说明 username 全局唯一的收益、限制及规范化规则 | 保持现有唯一索引，明确跨商家重名与系统管理员登录的取舍 |
| 明确 MySQL 8.0.16 是 CHECK 能力下限及后续版本验收方法 | 防止旧服务器静默忽略约束；不把最低版本当部署推荐版本，不虚构镜像标签 |
| 统一八项统计最终建议、区间示例及支付后取消/零金额说明 | 消除默认口径的多种解释，区分退款笔数与订单去重数；建议仍待确认，不宣称净收入或商品净销量 |
| 补充类型边界、登录名、租户过滤及订单时间反例测试建议，更新检查与确认清单 | 使复核结论可在获准后验证；本次只做静态检查，保留原表名、字段、索引和架构 |

- v0.1：完成初版 10 表、ER 图、DDL 与统计候选建议。
- v0.2，2026-11-05：完成本轮针对性复核；仅更新本文件，不执行 SQL，不进入 API 设计。
- v0.3 草案，2026-11-05：完成支付金额方案与退款时间专项复核；仅更新本文件，待开发者确认，不进入 API 开发。
- v0.4，2026-11-05：已确认业务规则修订版，正式落实全额支付、退款资格与时间、零金额计数和 CNY；其他未确认方案保留待确认标记，停止等待审核。
- v0.5，2026-11-06：仅同步 Milvus 2.6.9 技术基线、collection 列名及向量数据管理设计；10 表/122 字段及已确认业务规则保持，不连接数据库、不执行 SQL。
- v0.6，2026-11-06：冻结第一版登录/用户名规则，保留字符规范化、密码算法、时区与金额舍入等待确认；只同步文档，DDL 与 V001 不变。
- v0.7，2026-11-06：冻结完整用户名规范，同步 V001 及文档的 username 列，保留 10 表/122 字段及全部既有索引、外键和 CHECK；不执行 SQL。
- v0.8，2026-11-06：仅同步 UTC/Asia/Shanghai、金额输入精度/内部 HALF_UP、BCrypt 成本 12/72 UTF-8 字节三项技术规范；V001 及有效表定义保持，不执行 SQL、不修改代码或运行环境。
- v0.8 补记，2026-11-09：按 V14 正式确认最小澄清历史来源快照展示与下载实时鉴权的边界；版本基线、10 表/122 字段、DDL、索引及所有约束不变。
