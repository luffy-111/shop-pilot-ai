# ShopPilot AI 数据库设计

版本：v0.4 —— 已确认业务规则修订版  
日期：2026-11-05  
依据：[需求文档](REQUIREMENTS.md) v1.0.1、[已确认架构](ARCHITECTURE.md)。

开发者已正式确认系统架构，并在本轮确认下列四项业务规则。本版以 v0.3 增量修订，不把本次确认扩大到其他设计事项；服务边界和 Qdrant 强制商家过滤沿用已确认架构。未修改需求及架构文件，未连接数据库、执行 SQL 或编写业务代码。

| 本轮已确认规则 | 正式落点 |
|---|---|
| 方案 A：仅支持全额支付 | paid_at 为空时 paid_amount 为 0；非空时 paid_amount = order_amount；退款、支付后取消都保留原支付金额及 paid_at |
| 所有退款必须基于已支付订单 | Java 校验原订单 paid_at 非空、requested_at >= paid_at；成功时再次校验 succeeded_at >= requested_at 和 succeeded_at >= paid_at，锁单检查成功金额与处理中预留 |
| 零金额可支付成功且计入支付订单数 | 应付与实付均 0、paid_at 非空也计一单，销售额贡献为 0；不能用 paid_amount > 0 判断是否已支付 |
| 首版仅支持 CNY | 全部金额单位为人民币元，使用 DECIMAL(12,2)，不加 currency 字段，不混算多币种；金额舍入规则仍待确认 |

**仍待确认的设计方案**包括时间存储/统计时区、默认七天范围及其他统计口径、用户名与整数映射、数据保留周期和具体部署版本，见第 10 节。DDL 中暂留这些原有方案供审核，并不表示它们已获业务确认。

## 1. 总体设计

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

Java 独占 MySQL 写入与查询，Python 通过既定内部 API 交回结果；登录态和短期授权仍放 Redis，向量与知识片段仍放 Qdrant，原文件仍在持久卷。工具调用次数有限，因此本版用 `agent_execution.tool_calls` JSON 数组记录多步调用，不增加第 11 张表；以后确需按工具跨执行统计时，再单独评审是否拆表。

### 1.1 公共约定

- InnoDB，字符集 `utf8mb4`，默认排序规则 `utf8mb4_0900_ai_ci`。机器标识、状态值、存储键采用显式区分大小写的排序规则，见 SQL。
- **待确认的整数映射方案**：DDL 暂沿用有符号 `BIGINT`，建议 Java/MyBatis 显式映射为 `Long`，主键使用 `BIGINT AUTO_INCREMENT`，所有引用键保持相同类型。原因、有效范围和跨服务表示见 1.2；本轮不改型、不引入分布式 ID 组件。
- **已确认的金额约定**：首版仅支持人民币 CNY，所有金额以人民币元为单位，统一使用 `DECIMAL(12,2)`，禁止 FLOAT/DOUBLE，不增加 currency 字段、不支持多币种混合计算。金额舍入规则尚未确认，不能自行采用四舍五入或依赖数据库隐式舍入。数量使用正整数。
- 时间统一用 `DATETIME(3)`，区分业务发生时间和记录创建时间。建议保存 UTC、Java 按待确认的业务时区换算；DATETIME 本身不携带时区。该存储约定也待确认；采用后所有数据库连接必须设置 UTC，才能正确使用 CURRENT_TIMESTAMP 默认值。
- 每表都有 `created_at`、`updated_at`：均为 `DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)`，后者带 `ON UPDATE CURRENT_TIMESTAMP(3)`。它们记录行创建和修改时间，不替代支付、退款、执行结束等业务时间。下文各表字段说明统一引用此定义。
- 使用真实外键与联合外键，删除/更新行为采用默认的限制行为，不级联删除经营与会话历史。账号、商家、商品采用状态停用；本版不加通用软删除字段、不设计历史清理功能。
- 状态使用可读的 VARCHAR 与 CHECK，不用数据库 ENUM。**MySQL 8.x 且版本不低于 8.0.16 是本 DDL 的硬性兼容要求**，不是可选优化；原因和版本核验方法见 1.3。具体补丁/镜像版本仍待定，本次未生成或修改构建配置。
- 本文的四项已确认业务规则必须落实；其余表结构细节、状态迁移及统计建议仍按各节的待确认标记处理，尚未实施。第 8 节区分已确认的支付事实/零金额计数/CNY 与其他统计建议，不从字段默认值推断确认状态。

### 1.2 BIGINT 与 Java Long 的统一方案

v0.1 使用的无符号 BIGINT 范围为 0～18446744073709551615，Java Long 范围为 -9223372036854775808～9223372036854775807，两者不完全匹配。Connector/J 的通用对象映射对 BIGINT UNSIGNED 使用 BigInteger，对有符号 BIGINT 使用 Long；不能因为当前 ID 较小，就认为无符号类型始终可以安全读入 Long。[Connector/J 类型说明](https://dev.mysql.com/doc/connector-j/en/connector-j-reference-type-conversions.html)

**本节方案仍待开发者确认**：建议采用 MySQL 有符号 BIGINT ↔ Java Long，字段字典与 DDL 暂沿用 v0.3 的一致声明，不重新改型。下列范围、剩余 INT UNSIGNED 映射及跨服务 ID 字符串规则均是该待确认方案的组成部分，不能因本轮确认支付规则而视为已批准。

- 所有 id、merchant_id、user_id、order_id 等引用标识有效范围为 1～Long.MAX_VALUE；主键由数据库从 1 自增产生，Java 不提供手工指定主键入口，并校验外部 ID 为正数。类型本身允许负数，正 ID 是写入约定与 Java 校验，不能宣称 BIGINT 天然禁止负数。
- 序号沿用正数 CHECK；file_size 沿用正数 CHECK；duration_ms、prompt_tokens、completion_tokens 改为有符号后补充可空且非负的 CHECK。未知用量仍为空，不改成零。
- 剩余 INT UNSIGNED 字段不在本轮改型，但它的最大值 4294967295 也超过 Java Integer。因此 quantity、line_no、index_attempt、chunk_count、embedding_dimension 显式映射为 Long，并校验在数据库类型范围内；不直接使用 Integer，也不新增类型处理依赖。
- Java → 前端、Java ↔ Python 的主外键 ID 均使用无前导零的十进制字符串，接收方校验范围；Python 的 int 不反向扩大 Java 可接受范围。Qdrant 的商家、文档 payload 标识使用同样字符串规范，见 4.1。Token 和计数不是资源 ID，不因这一规则一律转成 ID 字符串。
- 如果保留无符号 BIGINT，就需统一 BigInteger 或额外限制其上界，增加映射与校验成本；本项目没有使用超出 Long 正数范围的必要，因此不选择该方案。
- 当前仅修改设计稿，未操作任何数据库；如果以后发现已经存在无符号表，必须先核对实际数据范围，再单独设计迁移，不能直接套用这份新库 DDL。

### 1.3 MySQL 版本与约束能力

8.0.16 之前的 MySQL 会解析但忽略 CHECK，无法落实金额、数量、订单状态及索引就绪条件。因此最低版本必须为 **8.0.16**；这只是语法与约束能力下限，不是建议部署这个早期补丁版本。[MySQL CHECK 说明](https://dev.mysql.com/doc/refman/8.0/en/create-table-check-constraints.html)

部署实施时需确认具体 MySQL 8.x 补丁版本及固定镜像标签，不能仅凭“8.x”或浮动 latest 认定兼容；版本锁定后同步部署配置和相关文档。当前尚无待更新的数据库构建/部署文件，本轮不创建这些文件，也不假定 MariaDB 等兼容产品行为相同。

允许在隔离测试库验证后，应核对实际服务器版本、SHOW CREATE TABLE 中的约束以及 CHECK 的 ENFORCED 状态，并使用违反约束的样本验证确实被拒绝。不能只看驱动版本或 SQL 导入没有报错；本次不连接数据库、不执行这些检查。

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
        varchar username UK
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
| username | VARCHAR(64) | 必填 | 所有商家及系统管理员共用的全局唯一登录名；大小写与规范化规则见下文 |
| password_hash | VARCHAR(255) | 必填 | 安全密码散列，不是明文或可解密密码 |
| display_name | VARCHAR(64) | 必填 | 展示名 |
| role | VARCHAR(24) | MERCHANT_ADMIN | MERCHANT_ADMIN / SYSTEM_ADMIN，不新增 RBAC 表 |
| status | VARCHAR(16) | ACTIVE | ACTIVE / DISABLED |
| last_login_at | DATETIME(3) | 空 | 最后成功登录时间 |
| created_at、updated_at | DATETIME(3) | 公共定义 | 创建、修改时间 |

角色与 merchant_id 的对应关系由 CHECK 约束。一个商家可有多个账号，但一个商家账号只归属一个商家；首版不提供迁移账号所属商家的操作。系统管理员不能以其空 merchant_id 创建商家会话或上传文档。

**全局唯一及本节规范化方案仍待确认，暂保留 username 原有唯一索引。** 若采用该方案，登录只需 username 和密码，不需要先填写商家编码；系统管理员与商家用户不会产生同名登录歧义。代价是两个商家不能各自注册一个 admin，停用账号也继续占用原用户名。本轮没有批准这项登录设计。

Java 在创建和登录时使用同一规范：去除首尾空白、转为小写、限制为 ASCII 字母/数字及下划线、短横线、点号，校验非空且长度不超过 64。数据库沿用 `utf8mb4_0900_ai_ci` 的不区分大小写唯一索引作最终并发防重；它还忽略重音，因此不能把其唯一性误认为字节唯一。ASCII 规范是应用输入规则，不由当前 VARCHAR 类型自动保证，display_name 仍可为中文且可重复。

改为 `(merchant_id, username)` 唯一会允许不同商家重名，但登录需增加可信商家定位，并单独处理 merchant_id 为空的系统管理员唯一性。本版不作这一变更，不增加字段或索引；全局唯一方案仍待开发者确认。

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
| request_id | CHAR(36) | 必填 | Java 生成的 UUID 追踪 ID，全局唯一；不是访问凭据 |
| status | VARCHAR(16) | RUNNING | RUNNING / SUCCEEDED / PARTIAL / FAILED / INTERRUPTED |
| started_at | DATETIME(3) | 必填 | 执行开始时间 |
| deadline_at | DATETIME(3) | 必填 | 本轮硬截止时间，启动恢复与超时检查使用 |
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

同一 execution_id 每个 role 至多一条，防止重试重复落用户消息/助手回复。sources 保存 document_id、chunk_id、来源名、真实可得的页码/标题等快照，不把跨存储 JSON 字段当作数据库外键；引用展示及下载仍由 Java 检查文档归属与状态。

部分助手回复允许只在终止时保存，不要求每个 SSE token 写库。后续构建上下文只选合适的已完成回复，并结合执行终态；PARTIAL/FAILED/INTERRUPTED 结果不能当作完整事实继承。

### 3.10 KnowledgeDocument：knowledge_document

| 字段 | 类型 | 空/默认 | 含义 |
|---|---|---|---|
| id | BIGINT | 必填，自增 | MySQL 文档主键，也是 Qdrant payload 的文档关联标识 |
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
| qdrant_collection | VARCHAR(128) | 空 | 实际集合名，READY 时必填 |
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

### 4.1 Qdrant 多租户隔离的落地约束

沿用已确认架构：**同一 Embedding 配置共用 collection，以 payload.merchant_id 强制过滤**，不改为每商家一个 collection，不增加 MySQL 向量表。collection 名称只标识向量配置，不能作为商家权限边界。

1. 每个片段必须带服务端确定的 merchant_id、document_id，均为规范化十进制字符串，例如 `"101"`；merchant_id 建 keyword payload 索引，写入和检索必须同类型，不能一边数字、一边字符串。普通 payload 索引是性能措施；具体 Qdrant 版本核实支持后可使用 is_tenant 选项，但它不能代替请求过滤，不在本轮新增部署调优决策。
2. Python 从经 Java 校验的短期执行上下文取 merchant_id，校验成功后由 RAG 入口统一构造不可缺省的租户条件。商家身份缺失、授权过期、格式错误时直接拒绝，不退化为全库检索；不得从模型、问题文本或浏览器参数取得可信商家身份。
3. **每一次向量检索都必须在 Qdrant 请求中包含 `must: merchant_id == 当前授权商家`。** 首次检索、多次工具调用、重试、无结果后的再次检索及评测入口都遵守；空结果不能通过移除过滤扩大范围。其他条件只能与租户条件 AND 组合，不能将其放进可选 should 条件。必须在向量检索前过滤，不能先全库检索再仅在 Python 中过滤。[Qdrant 多租户示例](https://qdrant.tech/documentation/examples/multitenancy/)
4. 文档 ID 过滤不能替代 merchant_id 过滤。片段写入、按文档清理和读取来源也要校验商家；清理使用 merchant_id 与 document_id 的交集。所有片段写入都验证所属文档，不能通过伪造 payload 改变归属。
5. 检索结果在进入模型前，仍按既定架构请求 Java 核验候选文档商家及 READY 状态，并检查实际片段归属。此步骤是补充校验，不能替代 Qdrant 请求本身的商家过滤。
6. 应用层过滤不是 Qdrant 自动行级授权：数据库凭据不下发给浏览器或模型。后续测试须检查每次实际 Qdrant 请求的过滤结构，并设置 A/B 商家内容高度相似、相同文件摘要、伪造文档 ID、缺失上下文、重试和无结果等负例。未运行前不能声称已证明不存在越权。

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

其他联合唯一键用于父表引用或幂等约束，完整定义见 SQL。索引遵循左前缀；订单状态可先在时间范围内过滤，避免在统计口径未定前，为每种状态/时间组合建立重复索引。若最终采用完成时间统计，再根据真实查询 EXPLAIN 评审 completed_at 索引。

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

index_attempt 防止迟到结果更新 MySQL，**不能单独阻止旧任务继续写 Qdrant**。必须遵循已确认架构：取消并确认旧尝试停止后再清理/重试；无法确认时不启动新尝试。Java 的 READY 校验阻止失败残片进入回答，仍不构成跨库事务。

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

首版所有金额均为人民币元。金额舍入规则仍待确认；不能擅自选择舍入方式、隐式转换超出两位小数的输入后声称原值通过校验。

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

未使用 IF NOT EXISTS，避免将已存在但结构不符的表误当成初始化成功。外键省略 ON DELETE/ON UPDATE，使用 InnoDB 默认限制行为。SQL 的时间默认值以采用 UTC 连接约定为前提。

v0.4 在 orders 新增已确认的全额支付 CHECK，保留原金额上下界与未支付金额约束；refund 保留本行状态及时间检查。所有退款记录的已支付资格、申请不早于支付、成功不早于支付及累计上限由 Java 负责，不能仅凭 DDL 保证。其他未确认的类型/状态设计暂沿用 v0.3，未在本轮批准。

```sql
-- 所有 DECIMAL(12,2) 金额均为人民币元（CNY）；不支持部分支付或多币种混算。
-- 金额舍入规则仍待确认，本 DDL 不定义输入转换或舍入政策。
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
    username VARCHAR(64) NOT NULL,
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
    qdrant_collection VARCHAR(128) NULL,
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
            AND qdrant_collection IS NOT NULL AND chunking_config IS NOT NULL
        )
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
```

## 8. 经营统计：已确认规则与待确认口径

### 8.1 已确认且必须落实

- 以 paid_at 是否存在判断支付事实，禁止以 paid_amount > 0 判断。已支付订单金额等于 order_amount，退款及支付后取消不改写原支付金额或时间。
- 零金额支付成功订单计入支付订单数，一单计一次，对实付销售额贡献为 0；paid_at 为空的零金额订单仍未支付，不混入支付订单数。
- 所有金额指标单位均为人民币元（CNY），使用 DECIMAL(12,2) 对应的精确金额，不混算其他币种，不把金额转为 FLOAT/DOUBLE。
- 以上不自动确认统计时间窗口、其他指标定义或舍入规则。金额展示与计算需要舍入时，具体方式仍待确认。

### 8.2 其余统计口径最终建议（仍待开发者确认）

延续 v0.3 的单一推荐方案，以下各行的归期、范围和聚合建议均未被本轮自动批准；其中零金额计数、支付事实保留和 CNY 是已确认的共同前提。

| 指标/规则 | 待确认的最终建议 | 理由与已确认边界 |
|---|---|---|
| 存储时间与统计时区 | 数据保存 UTC；业务展示、自然日边界、按日聚合使用 Asia/Shanghai | Java 将业务边界转为统一存储时间；时区方案尚待确认，不能用机器默认时区替代 |
| 最近七天 | 最近七个完整自然日，不包含今天；业务时区区间为 [今天零点减7天, 今天零点) | 左闭右开；同轮工具共用锚定时刻，追问继承同一区间；默认范围仍待确认 |
| 实付销售额 | 当前商家、paid_at 在区间内的订单求 SUM(paid_amount)，展示退款前原支付额 | 按支付时间归期仍待确认；保留原支付事实和零金额贡献为 0 已确认，金额为 CNY |
| 支付订单数 | 对同一支付区间集合 COUNT(*) | 按 paid_at 归期仍待确认；零金额成功订单必须计入，一单一次已确认，不额外要求 paid_amount > 0 |
| 商品销量 | 同支付区间订单连接 order_item，按 product_id 求 SUM(quantity)，标为“支付商品件数（退款前）” | 归期、是否计支付后取消订单原件数仍待确认；现有订单级退款不能支持商品净销量计算 |
| 退款金额 | 当前商家、status = SUCCEEDED、succeeded_at 在区间内的 refund 求 SUM(amount) | 按成功时间归期、是否包括历史订单退款等统计细节仍待确认；金额为 CNY |
| 退款笔数 | 对上述成功退款集合 COUNT(*) | 一单两次成功退款计两笔为统计建议，仍待确认 |
| 退款订单数 | 对同一成功退款集合 COUNT(DISTINCT order_id) | 同订单区间内去重，跨日趋势不能直接相加；仍待确认 |

所有数据访问仍必须限定可信 merchant_id，这是已确认架构的隔离要求。若采用以上统计建议，支付集合包括在所选区间内有支付事实、后来取消或退款的订单，保留原支付额；未支付取消订单不进入支付集合。归期与指标定义待审核，但不能通过抹去原支付事实改变原始数据。

仅作候选口径演示：锚定时刻为 2026-11-05 10:00（Asia/Shanghai）时，建议最近七天为 [2026-10-29 00:00, 2026-11-05 00:00)，若采用 UTC 存储，对应 [2026-10-28 16:00, 2026-11-04 16:00)。这不是已确认时区或默认窗口。用户明确指定其他范围时应显示解析后的实际区间。

延续待确认的配套建议：

- 不把本期实付销售额减本期退款直接称作本期订单净收入；退款可能来自更早订单。展示差值时建议仅标“期间收支差额”。
- “下单数”若单独展示，按 ordered_at 并明确标签；经营概览建议配对实付销售额与支付订单数，避免混用分母。
- 商品金额如展示，使用历史 line_amount 并说明无法分摊的订单级优惠/费用；不能用当前价格重算，不能伪造商品净销量。
- 查询成功但集合为空时，金额/计数返回零并说明无符合条件数据；失败不能伪装成零。退款率暂不默认计算，比较区间、比例及其舍入规则待确认。
- 金额舍入方式尚未确认，CNY 和 DECIMAL(12,2) 的确认不等于确认任何四舍五入方式。

实现时先分别聚合订单、明细与退款，防止多明细与多退款同时连接造成金额乘倍。上述指标建议获确认前，不创建统计接口或把候选口径当作正式产品规则。

## 9. 初始化测试数据与预期结果

本次不生成或执行 INSERT，不创建真实账号；以下是静态设计的未来验收计划，不是运行结果。所有金额样本均为人民币元（CNY），仅使用精确到两位小数的值，避免在舍入政策未定时暗含默认处理方式。仅在另行允许后，才在隔离测试库执行 DDL 和数据验证。

### 9.1 初始化顺序

merchant → sys_user / product → orders → order_item / refund → conversation → agent_execution → chat_message；knowledge_document 在商家和用户存在后写入。执行记录先于消息插入，避免循环外键；退款写入/历史导入必须经 Java 锁单校验，不能只靠样本 INSERT 声称验证了跨表规则。密码由确认后的安全组件生成散列。

### 9.2 保留原设计的覆盖范围

| 场景 | 样本与后续预期 |
|---|---|
| 商家与用户隔离 | A/B 商家及 A 内两个用户；跨商家明细、退款引用被外键拒绝，同商家不同用户会话访问由 Java 拒绝 |
| 商品与订单历史 | 修改商品当前名称/价格，旧订单名称、单价、行金额快照保持；所有金额按 CNY 理解 |
| 状态与时间 | 覆盖 CREATED/PAID/COMPLETED/CANCELLED，检查既有时间组合；完整迁移语义仍待确认 |
| 时间边界 | 起点、终点、午夜、空区间按候选时区/窗口评估，不能把待确认口径写成正式验收业务规则 |
| 多轮与执行 | 三轮追问、重复请求、同会话并发和 PARTIAL/FAILED/INTERRUPTED，按原有设计检查去重、顺序和失败事实 |
| 文档与用量 | READY 必要配置、旧索引尝试回写、Token 未知保持 NULL、来源校验、跨商家相似片段每次检索均带商家 must 条件 |
| Long 与 INT UNSIGNED 映射 | 方案尚待确认；保留越界、负 ID、JavaScript 大整数、负用量等未来验证样本，不宣称映射已获批准 |
| username | 全局唯一与规范化尚待确认；保留 admin/ADMIN、并发重名及停用账号占名样本，待方案获准后验证 |
| 版本与持久化 | MySQL 8.0.16+ 约束能力、具体镜像与 Qdrant 版本待实施核实；文档样本不代替真实检索、恢复或引擎验证 |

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

以下虚构日期只用于候选 Asia/Shanghai 时区演示；该时区及 UTC 存储仍待确认。若最终采用 UTC，再统一转换写入，不用导入时间替换业务时间。

| 记录 | 下单/申请时间 | 支付/成功时间 | 人民币金额与状态 |
|---|---|---|---|
| O1 | ordered_at = 2026-10-30 09:55:00 | paid_at = 2026-10-30 10:00:00 | 应付/实付 100.00，PAID |
| O2 | ordered_at = 2026-11-01 11:55:00 | paid_at = 2026-11-01 12:00:00 | 应付/实付 50.00，PAID |
| O3 | ordered_at = 2026-11-02 11:55:00 | paid_at = 2026-11-02 12:00:00 | 应付/实付 0.00，PAID |
| R1，关联 O1 | requested_at = 2026-10-30 10:05:00 | succeeded_at = 2026-10-30 10:06:00 | 20.00，SUCCEEDED |
| R2，关联 O1 | requested_at = 2026-10-31 09:00:00 | succeeded_at = 2026-10-31 09:01:00 | 10.00，SUCCEEDED |
| R3，关联 O1 | requested_at = 2026-10-31 10:00:00 | succeeded_at = NULL | 5.00，FAILED |

按已确认支付规则，三张订单都通过全额相等条件，其中 O3 必须计入支付订单数。若采用第 8.2 节待确认口径，并用候选业务区间 [2026-10-29 00:00, 2026-11-05 00:00) 聚合，则手算预期为：

- 实付销售额 150.00 元（CNY），支付订单数 **3**，不是 2；其中 O3 贡献金额 0、订单数 1。
- 候选商品销量口径下，P1 为 3 件、P2 为 1 件、P3 为 1 件；商品归期和是否采用退款前件数仍待确认。
- 候选退款口径下，成功退款额 30.00 元（CNY）、退款笔数 2、退款订单数 1；失败退款 5.00 不纳入该候选成功退款统计。
- 退款后 O1.paid_amount 仍为 100.00，paid_at 仍为原支付成功时间。边界反例另用独立样本，不混入本基准求和。

上述是静态手算预期，不是已执行的统计结果；候选区间和其他聚合方式也不因样本可计算而视为已确认。READY 文档样本仍需实际文件和向量索引，不能仅伪造 MySQL 状态声称 RAG 验证完成。

## 10. 静态检查、剩余待确认事项与后续阶段

### 10.1 本轮检查范围

保留原 10 张表、122 个字段、原类型、索引及 10 个外键。有效 DDL 仅新增 ck_orders_full_payment；保留原订单金额上下界、未支付金额检查、退款状态和本行时间检查，共 48 个具名约束。静态核对引用类型、父键、名称唯一性与长度、字段字典/ER/DDL/测试说明一致性和代码块闭合；检查三项金额约束可同时满足，并允许零金额支付成功。

需求、架构文件以哈希对比确认未修改。本次未连接 MySQL、未执行任何 SQL、未运行 Java 业务或并发测试、未验证查询计划或性能，也未渲染 Mermaid。静态检查不等于真实引擎接受 DDL 或业务已实现；这些需另行允许后在隔离环境验证。

### 10.2 四项规则已确认，不再重复请求批准

全额支付、所有退款的支付资格与申请/成功时间、零金额支付计数以及 CNY 已确认，按 6.5、6.6 和 8.1 落实。Java 跨表、跨行与历史保护职责已经明确，后续必须实现并验证，不能当成纯 DDL 已保证。

### 10.3 尚待确认的设计事项

1. UTC 存储、连接时区及 Asia/Shanghai 业务时区方案。
2. 最近七个完整自然日、不含今天的默认范围及左闭右开边界。
3. 其他经营统计口径：实付销售额/支付订单数按何时归期，退款金额/笔数/去重订单数的范围，商品销量与支付后取消订单如何统计，比较区间和比例；零金额支付必须计数不在待确认范围内。
4. username 全局唯一、规范化与停用账号占名规则。
5. 有符号 BIGINT ↔ Java Long、剩余 INT UNSIGNED 映射 Long，以及跨前后端/双后端 ID 字符串表示。
6. 金额舍入规则；CNY 与 DECIMAL(12,2) 已确认，不因保留该项而重新打开币种选择。
7. 对话、Agent 执行记录、工具明细和上传原文件的保留周期与未来清理方式。
8. MySQL 具体补丁版本及固定 Docker 镜像标签；CHECK 实际执行需要 MySQL 8.x 且不低于 8.0.16，最低能力要求不能用待选版本绕过。
9. Qdrant 具体版本及可选 keyword/is_tenant 租户索引能力；每次检索必须进行可信商家过滤是已确认架构要求，不在本轮重选。
10. 原有完整订单状态迁移与完成/取消语义仍保留待确认，除本轮明确确认的全额支付与支付后取消保留事实外，不扩大确认范围。

### 10.4 是否进入 API 设计

四项核心支付/退款规则已明确，未发现需要新增表或改变架构才能落实的阻塞；跨表约束依赖未来 Java 事务实现，是明确职责而非已解决的运行验证。建议开发者审核 v0.4，并至少确认影响接口时间参数、统计返回值、账号与 ID 表示的剩余事项后，进入 API 接口设计阶段；资源版本和保留周期可在相关实施前继续锁定。

本轮到此停止，不创建 API.md，不生成 Controller、Service、Mapper 或其他业务代码，等待开发者审核与下一阶段授权。

## 11. 官方语法参考

- [MySQL 8.0 CHECK 约束](https://dev.mysql.com/doc/refman/8.0/en/create-table-check-constraints.html)：8.0.16 起实际执行 CHECK；NULL/UNKNOWN 语义需要显式处理；不能使用子查询做跨行约束。
- [MySQL 8.0 外键](https://dev.mysql.com/doc/refman/8.0/en/create-table-foreign-keys.html)：父子键需匹配并有索引；InnoDB 默认限制存在引用的删除/更新。
- [MySQL 日期时间类型](https://dev.mysql.com/doc/refman/8.0/en/datetime.html)：DATETIME 与 TIMESTAMP 的时区处理不同，不能假设 DATETIME 自动转 UTC。
- [MySQL 联合索引](https://dev.mysql.com/doc/refman/8.0/en/multiple-column-indexes.html)：联合索引的左前缀使用原则。最终索引效果需实际数据和查询计划验证。
- [Connector/J 类型映射](https://dev.mysql.com/doc/connector-j/en/connector-j-reference-type-conversions.html)：有符号 BIGINT 与 Java Long 匹配；BIGINT UNSIGNED 的通用对象映射为 BigInteger，INT UNSIGNED 为 Long。
- [Qdrant 多租户示例](https://qdrant.tech/documentation/examples/multitenancy/)：payload 租户字段与逐次查询过滤共同落实共享 collection 的租户检索范围。

## 12. 修改记录与原因

以下历史条目保留各版本当时的确认状态；历史“待确认”或“候选”描述不覆盖 v0.4 已确认规则。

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
| 全部 BIGINT 改为有符号，字段说明与完整 DDL 同步；补充 Java、Python、前端和 Qdrant ID 表示 | 避免超过 Java Long 范围；主外键类型一致，不加字段；保留 INT UNSIGNED 并明确 Long 映射 |
| 增加执行耗时与 Token 可空非负 CHECK | 去掉 UNSIGNED 后补回计数语义，未知值仍允许 NULL；文件大小和序号已有正数约束 |
| 补充 Qdrant 多租户操作规则与负例检查 | 沿用共享 collection，确保每次检索、重试及评测都有不可缺省的商家 must 条件；payload 索引不等于权限控制 |
| 以状态时间矩阵、支付金额关联和时间先后 CHECK 替换原不完整订单约束 | 阻止状态与完成/取消时间矛盾及时间倒置，不增加字段或状态；历史迁移仍交 Java 校验 |
| 说明 username 全局唯一的收益、限制及规范化规则 | 保持现有唯一索引，明确跨商家重名与系统管理员登录的取舍 |
| 明确 MySQL 8.0.16 是 CHECK 能力下限及后续版本验收方法 | 防止旧服务器静默忽略约束；不把最低版本当部署推荐版本，不虚构镜像标签 |
| 统一八项统计最终建议、区间示例及支付后取消/零金额说明 | 消除默认口径的多种解释，区分退款笔数与订单去重数；建议仍待确认，不宣称净收入或商品净销量 |
| 补充类型边界、登录名、租户过滤及订单时间反例测试建议，更新检查与确认清单 | 使复核结论可在获准后验证；本次只做静态检查，保留原表名、字段、索引和架构 |

- v0.1：完成初版 10 表、ER 图、DDL 与统计候选建议。
- v0.2，2026-11-05：完成本轮针对性复核；仅更新本文件，不执行 SQL，不进入 API 设计。
- v0.3 草案，2026-11-05：完成支付金额方案与退款时间专项复核；仅更新本文件，待开发者确认，不进入 API 开发。
- v0.4，2026-11-05：已确认业务规则修订版，正式落实全额支付、退款资格与时间、零金额计数和 CNY；其他未确认方案保留待确认标记，停止等待审核。
