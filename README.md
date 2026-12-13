# ShopPilot AI

ShopPilot AI 帮助外卖商家查看经营概览、查询商品和订单、统计销售额，并通过带原文引用的知识库问答查阅门店规则。

**[当前交接](docs/CURRENT_PROJECT_HANDOFF.md)** · [开发规则](AGENTS.md) · [测试指南](docs/TESTING.md) · [需求](docs/REQUIREMENTS.md) · [API 契约](docs/API.md)

## 快速开始

| 目标 | 从这里开始 |
| --- | --- |
| 体验商家工作台 | 在 `frontend/` 首次运行 `npm ci`，再用 `npm run dev:mock` 启动本地演示。账号和环境说明见 [前端指南](frontend/README.md) |
| 启动开发服务 | 按 [Java 环境变量与连接池](backend-java/README.md#环境变量与连接池) 和 [Python 配置与启动边界](agent-python/README.md#配置与启动边界) 准备隔离的开发配置，再看 [启动](#启动) |
| 验证改动 | [测试指南](docs/TESTING.md) 列出工作目录、依赖、离线测试、共享契约和真实服务边界 |
| 接手任务 | 阅读 [开发规则](AGENTS.md)，从 [当前交接](docs/CURRENT_PROJECT_HANDOFF.md) 核对已发布版本、实际开关、待验收项和下一步 |

## 请求如何执行

```mermaid
flowchart LR
    UI[Vue 3 商家工作台] -->|HTTP / SSE| Java[Spring Boot 业务后端]
    Java --> DB[(MySQL)]
    Java --> Cache[(Redis)]
    Java -->|授权执行| Agent[FastAPI Agent]
    Agent -->|上下文、只读工具、来源核验| Java
    Agent -->|商家隔离检索| Vector[(Qdrant)]
    Agent -->|按配置调用| Model[模型服务]
```

[Java](backend-java/README.md) 管理登录、商家权限、执行记录、业务数据与文档状态。[Python](agent-python/README.md) 编排模型和工具，独占 Qdrant 访问。Java 在提交前复核工具回执或知识来源。设计沿革见 [架构设计](docs/ARCHITECTURE.md)，部署材料见 [deploy](deploy/README.md)。

## 迁移与验收索引

下表保留各阶段的验收范围。运行制品与未关闭事项统一见 [当前交接](docs/CURRENT_PROJECT_HANDOFF.md)。

| 验收入口 | 阶段记录 |
| --- | --- |
| [V004 测试库](docs/V004_BATCH02_B2_MIGRATION.md#当前状态) | `TEST_DATABASE_MIGRATION = CLOSED` |
| [V004 业务库及迁移总验收](docs/V004_BATCH02_C_BUSINESS.md#最终验收与关闭) | `BUSINESS_DATABASE_MIGRATION = CLOSED`、`V004_DATABASE_MIGRATION = CLOSED`、`APPLICATION_COMPATIBILITY_SMOKE = PASS` |
| [Phase 11 实施计划](docs/PHASE11_AGENT_PLAN.md) | 统一路由、可信历史与澄清的分阶段验收 |
| [V1 全栈联验汇总](docs/V1_INTEGRATION_REPORT.md) | Integration 01 `PASS`、Integration 02 `PARTIAL`、Integration 03 `PASS` |
| [V1 Final 商家端体验优化](docs/V1_FINAL_UI.md) | 前端统一设计、移动端底部导航、未付款口径、助手知识库引导与知识库状态说明；人工视觉验收 `PASS` |
| [部署工程准备](docs/DEPLOYMENT.md) | 记录当时尚未部署的 Compose、Dockerfile、Nginx、迁移与备份方案 |
| [V1.1.0 发布报告](docs/V1_1_0_RELEASE_REPORT.md) | OCI 原生服务部署、工具调用与知识问答复验 |

## Java 开发环境

- JDK 17。
- Maven 3.6.3 或以上，本机已验证版本为 3.9.15。
- Spring Boot 4.1.2（开发者已确认），由 Maven 管理依赖，不需要单独安装。
- MyBatis：已锁定并验证 MyBatis Spring Boot Starter 4.1.0，适配现有 Spring Boot 4.1.2。
- MySQL 8.x、Redis（沿用现有 Redis 7.x 基线，具体补丁版本待定）。

Spring Boot 4.1.2 的官方要求允许 JDK 17 和 Maven 3.6.3+，本项目继续使用 JDK 17。MyBatis Starter 4.1.0 已完成依赖树、测试及启动验证；原架构文档中的候选版本记录保留为历史设计说明，不修改已冻结文档。当前持久层依赖及运行方式见 [Java 持久层说明](backend-java/README.md)。

以下 V15-A 和公共基础设施小节保留阶段性实现与验收记录。后续聊天、SSE 与知识库的公开接口见 [API 文档](docs/API.md)。

## V15-A 执行基础设施（2026-11-09）

- 新增 [V002 来源迁移文件](database/migrations/V002__add_execution_source.sql)，只增加 agent_execution.execution_source VARCHAR(32) NULL DEFAULT NULL。V001 原 10 表/122 字段不变，V002 目标 123 字段，外键/索引/38 CHECK 不变。V15-A 当时只在专用测试库 shop_pilot_auth_test 应用 V002，结果为 10 表/123 字段、agent_execution 23 列。后续业务库迁移结果见 [V004 最终验收](docs/V004_BATCH02_C_BUSINESS.md#最终验收与关闭)。应用和测试均不自动迁移。
- 新执行固定 CHAT_API，历史/人工未知来源 NULL；可信身份和会话行锁下原子写执行、USER、序号及更新时间。幂等键完整匹配 `[A-Za-z0-9._:-]{1,64}`，原文精确比较，同会话所有来源的 RUNNING 均阻止并发。
- 执行截止 started_at + 180 秒，单模型 60 秒、最多 6 次模型/5 次工具为冻结契约；本阶段仅保存和校验结果，不调用模型。结束短事务可写唯一 ASSISTANT 和终态，提交后才撤销授权。
- Grant 为 32 字节随机值，Redis 仅存 SHA-256 摘要，正向/反向键各 210000 ms、不续期；绑定原登录态，每次核验 MySQL 状态、来源、截止和当前权限。签发失败保留 USER 并尝试条件 FAILED 补偿；MySQL 与 Redis 没有分布式事务，撤销失败不改写已提交成功。
- 恢复默认关闭；启用前验证来源列，有界查询、逐条锁后复查精确 CHAT_API/RUNNING/过期，只收敛这些记录，不触碰 NULL 历史，不造消息或耗时。真实测试仅显式自建 ID，不做全局恢复。
- 两个方向的内部服务凭据由环境变量注入，缺失/相同拒绝使用；四动作仅 context.read、sales.read、products.top.read、refunds.read。没有内部 HTTP 路由或新依赖。

本轮补齐 44 项覆盖后，完整集成验收 323 项、普通测试 790 项均通过；Maven verify 和 Boot JAR 成功，等待负责人审核后手动提交，未执行 Git 写操作。运行与验证、分阶段测试命令和当前限制见 [Java 后端说明](backend-java/README.md)。原 5 秒数据库预算不等于完整 HTTP 链路硬截止；V15-A 也不能硬取消阻塞中的提交/回滚。不得自动执行 V002 或混用开发库和测试库。

## Java 公共基础设施

已实现 ApiResponse、字段校验错误对象、ErrorCode、BusinessException、全局异常处理、RequestIdFilter、ApiErrorWriter 和 Jackson 3 配置。代码位于 com.shoppilot.backend.common 与 config，使用现有 Maven 依赖，无 Lombok。

- 普通 JSON 返回 code/message/data/timestamp/requestId，data=null 保留；HTTP 状态按错误码设置。
- HTTP 405、406 和一般请求 Content-Type 415 使用开发者已确认的三个业务码；文件格式错误单独处理。
- /api/v1 与 /internal/v1 使用 X-Request-ID。外部 UUID Header 先校验，仍由 Java 生成主追踪 ID；内部 ID 仅供未来认证层校验授权后采用。Request ID 不参与身份认证。
- Actuator 保留原始响应；SSE 和文件不自动包装，响应已提交后不写入 JSON。
- 基础设施验证 Controller 仅存在于测试源码；生产源码已实现 V01～V14。默认测试不连接数据库或 Redis；integration 排除专用写入夹具并固定专用 MySQL，auth-integration 运行认证测试，business-integration 包含 V01～V14 及新增执行真实测试。真实业务测试仅使用 shop_pilot_auth_test 和 Redis DB 15，不混用多个 Profile，按阶段显式选择测试类。命令与历史测试结果见后端说明，业务库独立迁移证据见 [V004 最终验收](docs/V004_BATCH02_C_BUSINESS.md#最终验收与关闭)。

API 协议和 Request ID 的完整规则见 [API.md](docs/API.md)。V12 已由负责人完成 ApiFox 验收并提交推送；只创建归属当前商家和用户的空会话，JSON 对象请求、title 可 null、strip 后 1～200 Unicode 码点、HTTP 201，不创建消息或执行、不调用模型。重复 POST 不幂等、不自动重试。5 秒服务端/10 秒调用方预算已确认；SQL 超时有实际约束，但提交和整条 HTTP 链路的 5 秒硬截止尚未保证，详见后端说明。

V13 为 GET /api/v1/conversations，仅接收 page（默认 1，1～10000）、page_size（默认 20，1～100），沿用现有整数解析，拒绝非法/未知/重复 Query 和 GET Body。只列出同一可信身份的 merchant_id + user_id 私有会话，SYSTEM_ADMIN 返回 403；固定 updated_at DESC、数值 id DESC，同一只读 REPEATABLE_READ 事务内 COUNT + 分页两次业务 SQL。保留空会话及 title=null，只返回已有四字段元数据；空页返回 200 和真实 total。数据库查询/事务 5 秒、调用方 10 秒，查询超时为 503 DATA_SERVICE_UNAVAILABLE，认证 Redis 故障为 503 AUTH_STATE_UNAVAILABLE，不承诺整条 HTTP 链路硬截止。V13 已由负责人完成 ApiFox 验收，并以 d40f2ef 提交推送，实际测试结果见 [Java 后端说明](backend-java/README.md)。

V14 为 GET /api/v1/conversations/{conversation_id}/messages，采用 seq_no 游标：仅 page_size（默认 20，1～100）和可省略的 before_seq_no，不接受 page/offset。首次取最新消息，后续严格小于游标；查询 page_size+1 条判断 has_more，公开 items 升序，next_before_seq_no 为本页最早序号或 null，无 total/COUNT。沿用商家+用户隔离及只读 RR，同一快照内两次业务 SQL；空会话 200，不存在/不可见 404。历史来源只投影快照白名单，不查实时文档状态，下载仍须重新鉴权；坏来源数据返回安全的 500。保留 5 秒数据库预算和全链路硬截止限制。V14 已由负责人确认 ApiFox 通过并以 49a67da 提交推送；V15-A 只实现 Java 内部基础，公开 V15/V16 和 Python Agent 尚未实现。

## 第一版登录规则

2026-11-06 已确认并冻结方案 A：全平台 username 唯一，使用 username + password 登录，不需要商家编号；用户名匹配不区分大小写，停用账号继续占名。密码仅保存安全哈希，登录成功后的 user_id、merchant_id、role 均由 Java 从数据库用户记录取得。

商家管理员必须关联 merchant_id；系统管理员首版沿用现有 CHECK 使用 NULL。登录入口的账号认证拒绝统一返回 401 LOGIN_FAILED、“账号或密码错误”；参数/依赖/限流错误仍遵循原 API，已登录请求的停用状态校验仍使用原规则。

用户名规范已冻结：原始输入长度 4～32，仅 ASCII 字母、数字、点号、下划线和连字符，首尾为字母/数字，特殊符号不能连续。统一正则 `^[A-Za-z0-9]+(?:[._-][A-Za-z0-9]+)*$` 使用完整匹配，并独立做长度校验；中文、空格、换行及其他 Unicode 输入直接 400 PARAM_INVALID，不 trim/strip、删除空白或自动修正。校验通过后 Java 使用 toLowerCase(Locale.ROOT) 转小写，注册/账号创建写入与登录查询采用同一规范，密码保持原输入语义。

V001 与数据库文档的 username 列统一为 `VARCHAR(32) CHARACTER SET ascii COLLATE ascii_general_ci NOT NULL`，保留 uk_user_username 全局唯一索引和停用占名；数据库负责最终并发防重，应用负责小写、最小长度及格式。重复用户名拒绝创建；当前没有自助注册接口，不在本轮新增其错误码或实现。现有身份认证失败仍统一 401 LOGIN_FAILED。

详见 [需求第 3.3 节](docs/REQUIREMENTS.md#33-第一版登录与用户名规则已确认并冻结)、[用户表说明](docs/DATABASE.md#32-usersys_user)。用户名、时区、金额与密码规范保持；认证已通过专用库真实测试，本轮商家商品查询复用现有可信身份，不开放注册或变更 V001。

## 第一版时间、金额与密码规范

- **时间**：所有 MySQL DATETIME(3) 约定保存 UTC，本身不携带时区；MySQL 服务端及连接会话必须显式为 UTC（+00:00），CURRENT_TIMESTAMP(3) 默认值/自动更新在 UTC 会话执行，不依赖操作系统默认时区。Java 使用 Instant，持久化层明确转换 UTC；Python 使用带时区的 UTC datetime。API 时间点统一输出 ISO 8601 毫秒精度、以 Z 结尾，前端转换为 Asia/Shanghai 展示；时间字段不能直接附加 Z 冒充转换。
- **金额**：仅 CNY，MySQL DECIMAL(12,2)、Java BigDecimal，禁止 double/float。外部金额最多两位小数，超限返回 400 PARAM_INVALID，不能静默修正；内部计算在明确记录的计算边界使用 RoundingMode.HALF_UP，最终金额保留两位。保留成交快照，不新增订单总额等于明细合计的约束。
- **密码**：Spring Security BCryptPasswordEncoder，初始 Cost Factor/strength=12，由编码器自动生成随机盐，数据库仅存完整哈希字符串，用 PasswordEncoder.matches() 校验。创建和登录均先检查原始密码最多 72 个 UTF-8 字节，超限返回 400 PARAM_INVALID，不截断或规范化，不自行管理盐或实现哈希；参数保持可配置，修改须审核。

经营统计采用[数据库文档第 8.2 节](docs/DATABASE.md)已确认的口径。最近七天取上海时区最近七个完整自然日，不含今天。实付销售额按支付时间归期，保留退款前原支付额。登录两小时有效、多设备独立 Token、Redis 摘要存储及幂等退出已实现，详见 [Java 后端说明](backend-java/README.md)。

## Phase 10 RAG 与向量数据库

负责人已批准 **Qdrant** 作为 ShopPilot AI 的唯一向量数据库，固定 `qdrant/qdrant:v1.20.2` 和 `qdrant-client==1.20.0`。独立单节点部署、Windows SSH 转发与实际连接验收见 [Batch 01 记录](docs/PHASE10_BATCH01.md)。历史 Milvus 2.6.9 选型及替换理由见 [ADR-01](docs/adr/ADR-01-qdrant-vector-database.md)。

- Phase 10 设计由 Java 持有身份、文档归属及 READY 状态，并通过 P05 核验候选文档。Python 管理向量索引及检索，各分支都强制使用可信 merchant_id，来源通过两端核对后才能用于回答。详见 [架构设计第 7.1 节](docs/ARCHITECTURE.md#71-qdrant-存储检索与租户隔离)。
- 当前 V001 中保留物理列 `milvus_collection`，现有 Java/Python 保留 503 `MILVUS_UNAVAILABLE`。两者的 Phase 10 兼容策略和改动边界见 [开发计划](docs/PHASE10_RAG_PLAN.md)。

## IDEA 配置

在 IDEA 中将 `backend-java/pom.xml` 添加为 Maven 项目，并将项目 SDK、
Maven 导入器和 Maven 运行器的 JDK 设置为 17。
IDEA 的 SDK 设置与终端使用的 Java 环境相互独立。

在 PowerShell 中检查 `java -version`、`javac -version` 和 `mvn -version`，
确认三者使用 Java 17。当前电脑如需临时切换，可执行：

```powershell
$env:JAVA_HOME = 'D:\Java\jdk-17'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
```

上述设置只对当前终端生效；其他电脑需要替换为自己的 JDK 17 安装目录。

## 构建与测试

日常验证从 [测试指南](docs/TESTING.md) 选择对应模块。Java 普通测试中有跨语言用例，请先准备 Python 虚拟环境。构建前保留 `backend-java/target/` 下的历史验收材料。

以下为早期基础设施构建记录，缓存路径只适用于当时的本机环境。

2026-11-05 的基础设施实施已使用 JDK 17.0.18、Maven 3.9.15 实际验证：首轮 `test` 为 37 项通过，补充边界样本后的最终 `verify` 为 **39 项通过，失败/错误/跳过均为 0**，并生成可执行 JAR。测试报告位于 `backend-java/target/surefire-reports/`，该轮构建日志位于 `backend-java/target/infrastructure-verify.log`。

2026-11-06 的 Milvus 技术同步按开发者追加授权修复 Java 错误码冲突，新增一个既有参数化 503 样本；离线 `verify` 实际为 **40 项通过，失败/错误/跳过均为 0，BUILD SUCCESS**，并重新生成可执行 JAR。当前报告仍在 surefire-reports，日志为 `backend-java/target/milvus-baseline-verify.log`。验证仅覆盖本地公共基础设施，不代表已连接 Milvus 2.6.9 或完成 RAG 验证。

本机存在两处既有 Maven 缓存，默认单一缓存缺少部分插件文件。本次通过 Maven 3.9 的缓存链离线复用，未改 POM、未更改全局 Maven 配置、未下载新依赖。在已切换 JDK 17 且位于 backend-java 目录时，复现命令如下；其他电脑应按实际缓存路径调整：

```powershell
$buildCache = Join-Path (Get-Location) 'target\maven-cache'
$cacheTail = 'D:\maven_box\apache-maven-3.9.15\mvn_repo,' + (Join-Path $env:USERPROFILE '.m2\repository')
mvn -o "-Dmaven.repo.local=$buildCache" "-Dmaven.repo.local.tail=$cacheTail" verify
```

当时的基础设施验证覆盖响应字段、错误处理、Request ID、Actuator、SSE 和文件响应。跨服务验收另见 [V1 联验记录](docs/V1_INTEGRATION_REPORT.md)。

## 启动

仅预览界面可直接使用前端 Mock。需要联调时，先核对隔离开发环境、内部服务地址和双向凭据。各模块在独立终端中从对应目录启动，命令本身不代表获准使用真实模型。

| 目录 | 启动命令 |
| --- | --- |
| `agent-python/` | `.\.venv\Scripts\python.exe -m uvicorn app.main:app` |
| `frontend/` | `npm run dev` |

在 `backend-java/` 目录执行：

```powershell
mvn spring-boot:run
```

按 `Ctrl+C` 停止服务。

构建成功后，也可以在 `backend-java/` 目录运行打包产物：

```powershell
java -jar target/backend-java-0.0.1-SNAPSHOT.jar
```
