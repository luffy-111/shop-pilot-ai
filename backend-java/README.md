# Java 后端：持久层、认证与业务只读查询

## RC 集成测试目标（Batch 04-C）

测试只读取受保护的进程环境，字段见 .env.auth-test.example。旧 VM 连接说明及历史命令已退役，不得复制执行。不要加载业务 .env。默认 mvn -o test 不需要远端服务。真实 IT 必须独立授权、显式选类、每个用途单独进程。不能直接启动整个集成 Profile，尤其是尚未迁移的 Phase 11 Socket 探针。

- AUTH_TEST_ENV 必须为 OSAKA_SSH_TEST。仅接受显式 IPv4 回环隧道，东京跳板和大阪目标身份由受控启动环境预核。端口 55823 对应 MySQL，55824 对应常规测试 Redis。程序不创建隧道，不切换目标。先独立确认 MySQL 实例 UUID 与 Redis run_id，不能用待测连接自填期望值。
- AUTH_TEST_SCOPE=BOOTSTRAP 仅供 AuthBootstrapIT。指定 shop_pilot_auth_test 与 shop_pilot_auth_test_user，保持空表独占。无需 Redis。
- RC_DB 仅供 MySQL 连接与时区 IT。RC 供执行、业务、需要登录写回或完整表结构的 IT。仅允许 shop_pilot_rc_integration_test 与 shop_pilot_rc_integration_test_user。资源尚未获准创建。AUTH_TEST_REDIS_USERNAME 必须匹配用途独立指定的 ACL 用户，RC 使用 shop_pilot_rc_redis，REDIS_ONLY 仅供 AuthRedisIT 使用 shop_pilot_auth_redis。AUTH_TEST_REDIS_PASSWORD 独立提供，不回退到数据库密码。Redis 必须指定 DB 15。上述 ACL 名为预期契约，未确认可用。
- MySQL 要求 UTC、TLS、MySQL 8.0 与精确账号来源。Redis 必须能够读取本连接身份及服务端标识。若现有权限不足，停止运行并提交审查，不自动提权。
- MySQL 断线专项受 auth.test.mysql.fault 系统属性与 AUTH_TEST_MYSQL_FAULT_DATABASE、AUTH_TEST_MYSQL_FAULT_SERVER_UUID 双重限制。Redis 故障专项受 phase07.redis.fault 属性、REDIS_FAULT 用途与 PHASE07_REDIS_* 隔离身份限制。仅为后续审批保留接口，禁止在日常环境启用。
- 在 Maven、IDE 或子进程中不要开启凭据跟踪、传递额外敏感变量或将凭据写入命令行。真实测试启动需先复核实际资源和专用权限。不得修改业务配置来满足测试。

## V15-B4-1 Batch 1：内部 SSE Decoder

`agent.sse.SseDecoder` 每个上游流独占一个实例，通过构造器传入同步帧接收器。顺序调用 `accept(byte[])` 或 `accept(byte[], offset, length)`，EOF 调用 `endOfInput()`；不支持并发或回调重入，不保留事件历史。

输出为不可变的 `BusinessFrame(event, data)` 或独立的 `Heartbeat.INSTANCE`。只接受固定的 `event: `、单行 `data: `、空行结构及 `: heartbeat` 心跳；每帧统一使用 LF 或 CRLF。拒绝 BOM、裸 CR、多行/重复/未知字段及不完整帧。16 KiB 按实际 UTF-8 字节计量，包含全部换行和最终空行；增量 UTF-8 校验不替换非法字符。

data 原文保持不变，仅检查单个 JSON 值的语法（拒绝重复成员及尾随 JSON）；业务对象 Schema、事件名白名单、身份、seq、顺序和 done 完整性留给下一批。空流 EOF 不表示成功；失败后实例停止接受输入，已交出的完整帧不回放，非法帧及后缀不交出。接收器抛异常也会停止 Decoder，调用方负责其自身的脱敏和业务失败处理。

使用 JDK 17，在本目录执行 `mvn -B -ntp -o -Dtest=SseDecoderTests test` 运行定向测试，`mvn -B -ntp -o test` 运行全部普通测试。本批不接入 HTTP、Controller、Finish、数据库或 Grant 撤销。

## V15-B1 第一阶段内部通信

本阶段新增 `POST /internal/v1/agent/context`，仅支持 CHAT。独立服务认证过滤器只保护该 POST 路径，不改变公开接口认证。服务密钥通过既有 `PYTHON_TO_JAVA_SERVICE_KEY`、`JAVA_TO_PYTHON_SERVICE_KEY` 映射；缺失、空白或相同时 Spring Bean 创建失败，不能等到首次调用才拒绝。

P01 在 ExecutionGrantService 内恢复可信身份并复用原双键、登录态及执行绑定校验，保留数据库读取后的第二次 Redis 原子检查。原 verify 入口、Grant TTL、签发/撤销、Finish 和 Recovery 规则不变。内部失效登录映射为 EXECUTION_GRANT_INVALID，不要求 Python 转发用户 Bearer。

响应仅含冻结的 13 个上下文字段，question 精确读取当前 execution 对应的持久化 USER 消息。全部校验成功后才采用执行 request_id，未确认策略显式为 null。不新增字段、迁移、公开接口或测试专用生产路由。

普通测试使用 application-unit.properties 的不同假服务密钥、不可用数据库端口及模拟授权存储，不依赖真实 MySQL/Redis。运行 `mvn test` 或不启用集成 profile 的 `mvn verify`；Boot JAR 构建不会代替服务启动验收。真实集成环境以后运行时必须另行显式提供两个有效且不同的服务密钥，不能复用普通测试假值。

以下 V15-A 内容保留为历史记录；当前补充依据 docs/V15-B_CONTRACT.md Supplement v1.1。

本文按阶段保留历史实现与验证记录。V01～V14 已完成并提交推送；本轮实现 V15-A 的 Java 执行持久化与授权基础，不开放注册、JWT、完整 Spring Security Web 链、V15/V16 HTTP、Python、模型或 SSE。主配置仍是 `src/main/resources/application.properties`。V001 和依赖不变；POM 只调整测试类包含/排除规则，旧业务方法保持。

## V15-A 执行持久化与授权基础（2026-11-09）

开始基线 main / 49a67da13e6a17611879e1b5d072300f4fa84ab7，工作区干净；V14 ApiFox 已由负责人确认通过并提交推送。以下保留最初实现记录；当前状态以覆盖补齐验收小节为准，后续 V14 等章节的“本轮”及验收状态保留为当时记录。

### 覆盖补齐验收状态（2026-11-10）

专用测试库 shop_pilot_auth_test 已获单独授权应用 V002，当前为 10 表/123 字段、agent_execution 23 列；实际业务库 shop_pilot 尚未迁移，须等 V15-A～V15-F 全部开发及整体验收完成后另行批准。应用和测试均不自动迁移。

上一轮实际执行 279 项真实测试及 790 项普通测试全部通过，但因 CHECK/F3/Grant/执行隔离的真实覆盖不足，结论为 ACCEPTANCE_BLOCKED。本轮只补齐测试与文档，未修改生产代码。新增 44 个测试实例已定向通过；完整集成验收 323 项、普通测试 790 项全部通过，失败/错误/跳过均为 0。Maven verify 再次运行普通测试 790 项并成功生成 Java 17 Boot JAR；重复运行不累计为不同用例。自动化验收结论为 FINAL_ACCEPTANCE_PASS，达到负责人审核后手动提交的前置条件，尚未提交 Git，也不代表业务库迁移获批。

真实 Redis Lua 与客户端故障注入分开记证据；故障注入不代表共享 Redis 断网。F3 当前只允许无工具事实/空数组与空经营上下文；无 Java 可信证据的非空事实或上下文必须拒绝，完整关联证据链留待 V15-D。Java Clock、180 秒期限、210 秒 TTL、默认关闭恢复及逻辑接受点不等于物理 COMMIT 硬截止的限制保持。

### 本轮实际验证明细

| 验证组 | 执行/通过 | 失败/错误/跳过 |
|---|---:|---|
| ExecutionSchemaIT | 18/18 | 0/0/0 |
| AgentExecutionIT | 23/23 | 0/0/0 |
| ExecutionGrantIT | 22/22 | 0/0/0 |
| ExecutionRecoveryIT | 21/21 | 0/0/0 |
| V01～V14 八类业务回归 | 230/230 | 0/0/0 |
| UtcInstantMappingIT / MySqlConnectionIT | 6/6、3/3 | 0/0/0 |
| 普通测试 / verify 的普通测试 | 各 790/790 | 各 0/0/0 |

新增 CHECK 17、F3 4、Grant 18、执行隔离与幂等 5 项，共 44；其中 4 项是测试客户端故障注入，包含真实 Lua 写入后丢失响应的补偿验证，不是物理断网。CHECK 拒绝断言 MySQL 3819 和目标约束名，F3 拒绝前先证明 DTO 结构合法，再比较真实执行、会话和消息行；Grant 期限测试使用可控 Java Clock，未修改原 deadline。

本轮证据位于 `target/coverage-20261110-212024/`：`real-test-results.json`、`added-case-evidence.json`、各阶段日志/XML、`unit.log`、`verify.log`。Schema/Agent/Grant 的定向运行是完整运行的子集，不重复累计；普通测试只按本轮实际 40 个类核对 XML。

十表行数均 0→0，Redis DB 15 总键数及本轮命名空间均 0→0；FixtureCleanup 无错误、无后台测试 JVM。未执行迁移、DDL、全局恢复或 Git 写操作。此前 RECOVERY_FIRST 的撤销未确认告警本轮未复现，具体原因仍为观察项；故障注入明确验证撤销未确认时已提交终态不被覆盖且不能继续授权。未发现新的 P0/P1。

### 持久化、事务与安全边界

AgentExecution 显式映射目标 23 列，BIGINT/Instant/JSON 沿用现有 Long、UTC TypeHandler 和 JSON 字符串。conversation → execution 行锁固定顺序，所有业务查询绑定可信 merchant/user/conversation。开始时验证原登录快照，检查全来源幂等与 RUNNING，USER 原文精确比较；执行、USER COMPLETE、序号递增和 updated_at 同一事务提交。结束时重新分配 ASSISTANT 序号，唯一角色键防重，写终态/耗时/JSON/用量后提交，不能覆盖终态。序号溢出拒绝，失败一起回滚；PARTIAL 执行允许 COMPLETE 消息。

结束 JSON 只接受白名单字段、三个固定经营工具和既定统计结构，校验参数/结果区间、金额/计数格式、Token 分项及累计溢出。任一模型用量未知则两项汇总 NULL；没有调用不能用 0 冒充未知。来源复用五字段 SourceView 并在保存前查本商家 READY 文档/文件名，历史读取不查当前状态。这不能证明向量 chunk 正文，后续 RAG 必须独立完成校验。不保存凭据、原始工具调试对象或隐藏推理。

执行 started_at+180 秒；单模型 60 秒，最多 6 次模型/5 次工具只保留为常量与结果校验，不代表已运行模型。正常 duration_ms 根据 Java 开始/结束 UTC 时刻差计算；恢复或无法准确测量时 NULL，不伪造重启前耗时。写事务 REQUIRES_NEW、REPEATABLE_READ、timeout=5，SQL timeout=5；不是完整 HTTP 硬截止，不能保证取消阻塞 COMMIT/ROLLBACK。不能在持有同会话锁时另起事务重锁。

MySQL 提交后才签发 Grant；提交不确定不重插、不发放、不调用 Python。签发失败保留 USER，独立短事务条件 FAILED/AUTH_STATE_UNAVAILABLE；补偿失败只保留定位等待收敛，不虚报已恢复。结束提交后 Redis 撤销失败只返回未确认，不改写成功。恢复后再返回 409 时先提交恢复事务，防止异常回滚。冲突结果保留 execution_id/status/status_url；V16 尚未实现，status_url 当前仅是未来协议定位。

### F2 统一权威时钟补充（2026-11-10）

Java UTC Clock 是 V15-A 执行生命周期的统一权威时钟：started_at 由 Java 生成，deadline_at=started_at+180 秒；Grant 按 Java Clock 与原执行 deadline 核验，210 秒 Redis TTL 不续期且不延长执行期限。Finish 在必要的 ASSISTANT、序号及相关写入完成后、终态 UPDATE 前最后取 Java acceptance_time，严格要求 acceptance_time<deadline_at；该时间同时用于 finished_at、duration_ms 和最终条件 UPDATE，不再由 MySQL UTC_TIMESTAMP 独立裁决。消息及会话更新时间是准备写入时刻，可以早于逻辑接受时刻。

写入前已识别过期时，沿用同事务收敛 INTERRUPTED 的返回语义；写入后才到期时抛 AGENT_TIMEOUT，使消息、序号及本事务修改整体回滚，原 RUNNING/deadline 保留，供后续同会话请求或受控恢复重新加锁后收敛，不在持有会话锁时另起事务。异常更新行数安全失败；提交结果不确定不盲重试。Recovery 一轮 keyset 扫描使用固定的注入 Java 时间截止锚点，锁后重新取得 Java 时间并复核来源、状态及期限；仅 CHAT_API/RUNNING 可恢复，全局恢复仍默认关闭。

逻辑接受点不保证 SQL 执行完成、物理 COMMIT 或 HTTP 返回都早于 deadline，也不保证硬取消 JDBC；数据库短事务预算不变。多 Java 实例仍要求时钟同步并监测跳变，不擅自修改系统/NTP。V002 已应用专用 shop_pilot_auth_test，不需再次迁移；shop_pilot 未获迁移授权。本补充不代表已通过整体验收。

### Grant 和内部认证

32 字节 SecureRandom → Base64 URL-safe，原始 Grant 只短暂留内存；IssuedGrant 禁止 JSON 输出 raw、toString 脱敏。Redis 保存：

```text
shop-pilot:auth:grant:<SHA256(raw)>       -> CHAT 授权上下文
shop-pilot:auth:grant-execution:<id>     -> grant_digest
```

两键均 PX 210000、不续期，通过 Lua 核验登录原值/PTTL、碰撞并原子写入；读取核验正向值、反向摘要、两键 PTTL、原登录值/PTTL。授权上下文绑定原登录 Token 摘要/身份快照、merchant/user/conversation/execution/requestId、四动作和时间。物理 TTL 不缩短为登录剩余时长，实际授权仍不能超过原登录或 180 秒 deadline。每次重新查当前用户/商家/角色和数据库精确 CHAT_API/RUNNING/deadline，查库后再次原子核验退出/撤销竞态；不通过 SCAN 猜键，不保存原始 Token。

撤销按 execution 反向键定位，匹配摘要、归属和预期值后精确删除；签发网络超时按可能已写入进行条件补偿。LoginAuthenticationService 保留 authenticate(String)，增加 authenticateSession；LoginSessionService 校验传入快照元数据与其原始 JSON 一致，防止内部构造错配身份，原接口规则保持。MySQL 与 Redis 不存在分布式事务或绝对消除所有跨存储竞态的保证。

动作仅 context.read、sales.read、products.top.read、refunds.read；工具名只映射三个固定动作，禁止任意 HTTP/SQL/写入/文件索引。InternalServiceAuthenticator 的入站 PYTHON_TO_JAVA_SERVICE_KEY 与出站 JAVA_TO_PYTHON_SERVICE_KEY 由环境注入，缺失或相同拒绝使用，不打印凭据。本轮未读取/创建真实服务密钥、API Key，也没有实现内部 HTTP 路由。

### 迁移、恢复与测试前置

[V002](../database/migrations/V002__add_execution_source.sql) 仅新增可空 execution_source，INSTANT，不回填、不加索引/CHECK、不带 USE，不自动执行。V001 保持原 10 表/122 字段/10 外键/38 CHECK；V002 目标 123 字段（执行表 23），原唯一/普通索引均不变。需负责人另外批准并先应用 Schema，再使用 V15-A，不能由应用/测试自动迁移。结构回退另行审批，优先关闭功能、回退应用并保留可空列。

execution.recovery.enabled 默认 false；普通测试和真实测试显式关闭全局恢复。开启前确认来源列，使用现有 status/deadline 索引有界 keyset 查询，逐条独立事务锁后重新读取 UTC 时间并精确比较 CHAT_API + RUNNING + deadline<=now。只更新符合者 INTERRUPTED，提交后撤销 Grant；NULL/大小写变体/其他来源/未过期/终态跳过，不造助手、不批量更新历史。测试专用 recoverSelected 只接受本轮显式候选，不进行全局扫描。

迁移前的只读预检曾发现测试库缺少来源列；随后已单独授权应用 V002。当前 MySQL 8.0.46、session +00:00、执行表 23 列且来源列存在；上述四类 IT 和 MySqlConnectionIT 已在测试库实际运行。此次覆盖补齐不重复迁移，不通过 Assumptions/忽略错误降低 Schema 要求。

新增测试在任何夹具写入前强校验固定 MySQL URL/账号/实际库、UTC、Redis DB 15 和来源列。写入限定本轮随机商家/用户/会话/执行，清理使用主键和归属，Grant 用精确反向键撤销；SCAN 仅核对自身 UUID 命名空间无残留，不挑选测试授权。每项核对十表行数和 Redis 键数恢复，不清库、关闭外键、FLUSHDB/FLUSHALL，不删除人工数据。

### 验证方法

使用 JDK 17 和已有 Maven 缓存，凭据只通过 AUTH_TEST_DB_PASSWORD、AUTH_TEST_REDIS_PASSWORD 注入；不在命令行打印值。不要同时启用多个集成 Profile。

```powershell
# 普通测试，不依赖 MySQL/Redis。
mvn -o test
# 旧接口完整回归；显式选择，避免与其他阶段混算。
mvn -o verify -Pbusiness-integration '-Dit.test=AuthLoginIT,AuthRedisIT,MerchantProductReadIT,OrderReadIT,AnalyticsReadIT,ConversationCreateIT,ConversationReadIT,ConversationMessagesReadIT'
# 单独 UTC 映射（只读 SELECT，固定专用库）。
mvn -o verify -Pintegration '-Dit.test=UtcInstantMappingIT'
# 专用测试库已应用 V002；执行前仍须核验目标和清理基线：
mvn -o verify -Pbusiness-integration
mvn -o verify -Pintegration
```

business-integration 包含新增执行测试；原 integration 排除这些写入测试，且固定专用数据库，不再继承开发库配置。integration 的 Redis 为不可达本机占位且 health 禁用，不连接开发 Redis；真实业务测试固定虚拟机 DB 15。POM 无依赖或插件版本升级。

最新结果见覆盖补齐验收状态；已有同 JVM 独立事务 SQL 并发和真实 Redis Lua 证据，不能描述为跨进程验收。物理断网、提交不确定的真实故障以及实际全局恢复不属于本轮；不以客户端注入或 Mock 代替。完成后不自动进入 V15-B。

### 最初交付的历史验收记录（迁移前）

使用 JDK 17、Maven 3.9.15 和既有离线缓存，没有安装/升级依赖。按本次日志中实际运行的类名匹配 XML，不累计历史报告或重复运行：

| 验证 | 实际结果 | 证据（target 下，构建产物不提交） |
|---|---|---|
| 全部普通测试 | 39 类、738 项，失败/错误/跳过均 0 | v15a-delivery-verify.log、surefire-reports 对应 XML |
| V01～V14 真实回归 | 8 类、230 项，失败/错误/跳过均 0 | v15a-final-regression.log、failsafe-reports 对应 XML |
| UTC 真实映射 | 1 类、6 项，失败/错误/跳过均 0，仅 SELECT | v15a-final-verify.log、UtcInstantMappingIT XML |
| Maven verify、Boot JAR | 成功；106 个生产 class 与本地编译结果逐字节一致，无测试 class | v15a-delivery-verify.log、backend-java-0.0.1-SNAPSHOT.jar |
| 当时 V15-A 新真实测试 | 4 类、19 个用例已编译，未执行；不是跳过或通过 | 当时执行表 22 列，等待单独授权应用 V002；不代表当前状态 |
| 静态 Schema/API | V001 字节不变；原 10 表/122 列/10 外键/38 CHECK/16 唯一及 13 普通索引不变；目标 123 列；28 接口/67 JSON 示例可解析 | ExecutionMigrationTests、静态 Diff/DDL 比较 |

V01～V14 回归的 API 类测试分别为认证 27、商家商品 17、订单 26、经营统计 75、创建会话 24、会话列表 28、历史消息 33，合计 230；另外 6 项 UTC 不混算为接口回归或 V15-A 新测试。首次真实回归被本机网络权限阻止，在允许测试进程连接后重新运行成功；新增执行测试没有为了绕过缺列而尝试写入或迁移。

实际只连接专用 shop_pilot_auth_test；真实业务回归使用 Redis DB 15，未连接 shop_pilot 或 Redis DB 14/0。旧回归仅写入自身临时夹具，最终十表行数和 Redis 总键数恢复，命名空间检查通过；没有删除人工数据或生成持久经营样本。全库 COUNT/Schema 预检只读，不读取人工消息正文。本轮没有 V15-A 真实写入、任何迁移 DDL 或全局恢复。

敏感信息扫描覆盖变更文件与测试报告/本轮日志，未发现当前测试凭据、私钥或报告中原始 Bearer Token；未读取模型 API Key。git diff --check 及新增文件空白/冲突标记检查通过。暂存区为空，main/HEAD 仍为 49a67da13e6a17611879e1b5d072300f4fa84ab7；共 24 新增、17 修改、41 文件，未 add/commit/push。

### 完整文件清单及职责

以下生产路径以 `src/main/java/com/shoppilot/backend/` 为根；测试路径以 `src/test/java/com/shoppilot/backend/` 为根。

| 新增生产文件（11） | 职责 |
|---|---|
| common/auth/ExecutionIdentity.java | 可信原登录摘要/身份快照与商家作用域 |
| common/auth/InternalServiceAuthenticator.java | 双方向服务凭据及固定工具动作映射，无路由 |
| config/ExecutionConfig.java | 180/60 秒、6/5 次常量与默认关闭恢复入口 |
| dto/StartExecutionCommand.java | 幂等键、原文及 ID 输入校验 |
| dto/FinishExecutionCommand.java | 终态/来源/用量/工具结果白名单校验、汇总和脱敏 |
| entity/AgentExecution.java | 目标 23 列执行映射，不作公开响应 |
| mapper/AgentExecutionMapper.java | 全归属显式映射、锁定、条件更新、有界恢复和 Schema 核验 |
| mapper/ChatMessageMapper.java | 唯一 USER/ASSISTANT 写入、原文读取及本商家 READY 来源查询 |
| service/AgentExecutionService.java | 开始/结束事务、会话锁与序号、幂等及失败补偿 |
| service/ExecutionGrantService.java | 随机摘要 Grant、210 秒 Lua、逐次权限核验和精确撤销 |
| service/ExecutionRecoveryService.java | 默认关闭、有界恢复、显式候选处理和迁移保护 |

| 修改生产文件/配置（4） | 原因 |
|---|---|
| mapper/ConversationMapper.java | 只新增锁、序号及更新时间方法，原 V12～V14 方法保留 |
| service/LoginAuthenticationService.java | 提取 SessionIdentity 入口，保留原 authenticate(String) 行为 |
| service/LoginSessionService.java | 复用原快照解析并验证元数据与原值一致，防止 Grant 内身份错配 |
| src/main/resources/application.properties | 默认关闭恢复、Grant 命名空间及空默认的服务凭据环境引用 |

| 新增测试文件（12） | 覆盖 |
|---|---|
| common/auth/InternalServiceAuthenticatorTests.java | 方向、缺失凭据、固定动作及拒绝任意工具 |
| dto/ExecutionCommandTests.java | 参数边界、原文、用量未知/累计/溢出、JSON 安全和预算 |
| mapper/AgentExecutionMapperTests.java | 23 列映射、全归属、来源字节比较与参数化恢复 SQL |
| mapper/ChatMessageMapperTests.java | 消息绑定与来源租户条件 |
| mapper/ExecutionMigrationTests.java | 固定 V001 字节指纹、V002 唯一批准变更 |
| service/AgentExecutionServiceTests.java | 原子顺序、幂等、回滚、提交不确定、补偿及终态不覆盖 |
| service/ExecutionGrantServiceTests.java | 摘要、TTL、不续期、身份/资源绑定、故障和精确补偿 |
| service/ExecutionRecoveryServiceTests.java | 默认不扫描、缺列拒绝、有界查询和显式自建候选 |
| persistence/AgentExecutionIT.java | 真实事务、锁并发、历史 NULL 兼容和 V14 消息读取；内含共享夹具 |
| persistence/ExecutionGrantIT.java | 真实 Lua/TTL、原登录撤销、多设备及数据库状态核验 |
| persistence/ExecutionRecoveryIT.java | 显式自建 ID、来源保护及并发恢复 |
| persistence/ExecutionSchemaIT.java | 只读目标 123 列及原约束验收，不自动迁移 |

| 修改测试文件/配置（7） | 原因 |
|---|---|
| persistence/MySqlConnectionIT.java | 固定专用库，执行表目标 23 列，迁移前明确不运行 |
| persistence/UtcInstantMappingIT.java | 连接前后核验专用目标和 UTC |
| service/LoginAuthenticationServiceTests.java | 验证快照入口复用原权限核验 |
| service/LoginSessionServiceTests.java | 拒绝原值与身份字段不一致的快照 |
| src/test/resources/application-unit.properties | 明确关闭全局恢复 |
| src/test/resources/application-auth-integration.properties | 专用环境保持，明确关闭恢复 |
| src/test/resources/application-integration.properties | 固定专用 MySQL/凭据，不继承开发连接；关闭恢复 |

| 其他文件（7） | 修改 |
|---|---|
| ../database/migrations/V002__add_execution_source.sql（新增） | 唯一批准的 INSTANT 增量，仅文件，未执行 |
| pom.xml | 仅调整集成测试包含/排除，不改依赖或版本 |
| ../docs/API.md | v0.14，冻结执行契约及已实现/未实现边界，不增路由 |
| ../docs/DATABASE.md | v0.9，保留 V001 历史 DDL，补充 V002 目标/字段/迁移与事务约束 |
| ../docs/ARCHITECTURE.md | v0.7，更新预算、Grant、来源限定恢复，服务边界不变 |
| ../README.md | 当前能力、迁移前置和测试入口 |
| README.md | 本轮流程、配置、全部文件、实测证据和限制 |

## V14 历史消息游标查询（2026-11-09）

开始时 main、HEAD 为已提交推送的 V13 `d40f2ef`，工作区干净。本轮仅实现 GET /api/v1/conversations/{conversation_id}/messages，不开发 V15/V16、消息写入或 Python Agent，不执行 Git add/commit/push。

### 冻结契约和执行流程

Path 和 before_seq_no 均采用 ReadRequest.positiveId：正规范十进制正数，1～Long.MAX_VALUE，拒绝 0、负数、正号、前导零、小数和溢出。Query 仅 page_size（默认 20，1～100，沿用已有整数解析）及可省略的 before_seq_no；不要求游标对应实际消息。空串、空白、非法值、未知/重复 Query、GET Body 均 400 PARAM_INVALID；page/offset/sort/merchant_id/user_id 不受支持，不并存 OFFSET 协议。

RequestIdFilter → LoginAuthFilter → ConversationController → ConversationService → ConversationMapper。商家和用户只来自同一个可信 LoginPrincipal；先用现有 findOwnedById 验证 merchant_id/user_id/conversation_id，不可见或不存在统一 404。随后 chat_message JOIN conversation 再绑定三个范围条件，参数化查询，不使用 ${}、动态排序、FOR UPDATE、COUNT 或 agent_execution JOIN，不按执行成功状态过滤。

首次省略游标取最新记录；后续严格 seq_no < before_seq_no。SQL 按 seq_no DESC 取 page_size+1 条，用额外行判断 has_more，实际只返回 page_size 条并反转为 ASC。has_more=true 时游标为本页最早消息序号字符串；没有更多或空会话时为 null。序号允许空洞，不补号，不用 next_message_seq 算消息数量。65 条消息默认依次返回 46～65、26～45、6～25、1～5，无边界重复。

HTTP 200 使用现有 ApiResponse，data 为 MessageHistoryView，仅 items/page_size/has_more/next_before_seq_no；没有 total/page/total_pages/offset。MessageView 严格为 id/execution_id/seq_no/role/content/status/sources/created_at，ID 与序号为字符串，正文原样保留，时间经 UTC TypeHandler 恢复并输出毫秒 UTC Z。空会话 200 空列表；持久化的 USER/ASSISTANT、COMPLETE/PARTIAL 均可见，FAILED/RUNNING/INTERRUPTED 执行不隐藏已有消息。未保存 delta 不恢复，不展示内部执行日志或推理。

### 来源快照与数据异常

负责人补充确认了 SourceView 的完整结构：document_id 为正规范 Long 正数 ID 字符串；chunk_id、original_filename 为必填非空字符串，不 trim、不新增格式或长度限制；page 可缺省/null，否则为 1～2147483647 的 JSON 整数；heading 可缺省/null，否则为原样字符串，允许空串。输出固定五字段，可选项缺失补 null。

SQL NULL 保留 JSON null，空数组保留 []；使用既有 Jackson 3 JsonMapper 解析完整 JSON，拒绝尾随多余 JSON并校验每个公开来源，只投影五字段，过滤额外内部元数据。非法 JSON、必填缺失或类型/值错误为 500 INTERNAL_ERROR，不静默清空、不回显原文或解析异常，不调整全局 Jackson 配置。V14 读取历史快照，不查询当前知识文档状态，后续文档改名不改写历史引用；下载必须重新校验当前身份、归属、权限及文档状态，本轮不实现下载。

### 事务、查询次数和超时

复用既有独立 REQUIRES_NEW、readOnly=true、REPEATABLE_READ 事务模板，V12 写事务及 V13 列表保持。正常及空会话固定两次业务 SQL：归属 SELECT + 消息 SELECT；不可见一次，参数/权限失败不执行消息业务 SQL。数据增加不增加次数，认证、夹具和清理不计入。归属查询后另一连接提交的新消息在本次响应不可见，在下一次请求可见；不同请求不承诺同一快照。

数据库查询/事务预算 5 秒、调用方等待 10 秒，Mapper/JDBC 超时共享事务剩余时间，操作边界及事务完成后检查单调时钟预算。数据库不可用/查询或事务超时为 503 DATA_SERVICE_UNAVAILABLE，认证 Redis 故障为 503 AUTH_STATE_UNAVAILABLE；不使用统计 504，不把错误伪装为空列表。5 秒不是整个 HTTP 链路绝对硬截止，不能硬取消所有认证、解析、连接池等待及阻塞中的提交/回滚；V12 既有边界没有被本轮解决。

### 文件范围与测试入口

新增五个生产文件：ChatMessage、MessageListQuery、MessageView、SourceView、MessageHistoryView；新增 DTO 测试和 ConversationMessagesReadIT。扩展现有会话 Controller/Service/Mapper 及三个测试类，注入现有 JsonMapper；不新增独立消息 Controller/Service，不修改公共分页 PageView、认证 Filter 或 TypeHandler。

API 更新至 v0.13；DATABASE.md 仅最小澄清来源快照展示/下载鉴权并保留 DDL；同步根 README 和本文。MessageHistoryView 是游标协议所需的额外响应类型，数据库文档是正式授权要求的直接冲突同步，共 7 个新增、10 个修改文件。无需 POM、迁移、依赖、架构或需求文档变更。

```powershell
# 在 backend-java 下使用 JDK 17 和既有依赖；本机缓存链用法见根 README。
mvn -o '-Dtest=Conversation*Tests,MessageListQueryTests' test
mvn -o -Pbusiness-integration '-Dit.test=ConversationMessagesReadIT' test-compile failsafe:integration-test failsafe:verify
mvn -o test
mvn -o verify -Pbusiness-integration
```

真实测试仅使用 shop_pilot_auth_test、同名专用账号、UTC 会话和 Redis DB 15，密码仅从环境变量读取；启动前校验目标。自建商家/用户/会话/执行/消息，记录所有主键及归属，按 chat_message → agent_execution → conversation → sys_user → merchant 精确清理，Redis 仅删除本次摘要键。每项和全套核对十表行数、Redis 键数与随机命名空间；不假设初始为空，不操作人工数据，不执行 V001、清库、关闭外键或 FLUSHDB/FLUSHALL，不生成商品、订单或退款数据。

故障采用注入，不停止共享服务；真实慢 SQL 在仅测试的拦截器中注入 SLEEP，验证 SQLTimeoutException 和 JDBC 取消，不等同于物理断网验证。执行计划使用本次自有、具有选择性的会话消息夹具，不强制索引，不据此承诺大型会话性能。

### 本轮实际验收结果

使用 JDK 17.0.18、Maven 3.9.15、既有离线缓存和环境变量凭据，未新增或升级依赖。以下最终执行的失败/错误/跳过均为 0：

| 检查 | 实际结果 | target 日志 |
|---|---|---|
| 游标 DTO 专项 | 28 项通过 | `v14-query-unit.log` |
| 会话普通专项 | Controller 87、Service 80、Mapper 5、原会话 DTO 32、新消息 DTO 28，合计 232 项 | `v14-special-unit.log` |
| 全部普通测试 | 649 项通过，原 537 + V14 新增 112 | `v14-unit-final.log` |
| V14 真实专项 | ConversationMessagesReadIT 33 项通过 | `v14-messages-integration.log` |
| 完整 business-integration verify | 普通 649、真实 230 项，BUILD SUCCESS，耗时 5分43秒，Boot JAR 构建成功 | `v14-business-final.log` |
| 真实分组 | V14 33、V13 28、V12 24、统计 75、认证 27、商家商品 17、订单 26；原 V01～V13 回归共 197 | 同上及本次对应 failsafe XML |

专项与全套重复执行不累加。原有断言保留；新增测试首次编译发现 ErrorCode 访问器拼写错误，改用既有 getStatus 后专项通过，没有更改错误码或降低断言。报告目录含旧 XML，按最终日志实际运行的类核对，不把历史报告混入本轮。JAR 为 `target/backend-java-0.0.1-SNAPSHOT.jar`。

实际验证：65 条消息完整翻四页，120 条消息验证最大 page_size=100 仍两次业务 SQL；首查和游标查询均按数值序号返回，序号空洞、非实际游标、相同/逆序时间戳、空会话、来源 null/[]/白名单及坏数据 500 符合规则。双商家、同商家双用户和不存在会话隔离通过；不可见一次 SQL，合法请求两次。另一连接在归属 SELECT 后提交的消息在当前快照不可见、下一请求可见；独立读取挂起并恢复外层写事务。精确 tokenA 摘要键 PTTL 不增加，会话计数器和更新时间、消息正文及状态均未被读取接口修改。

最终 EXPLAIN 使用生产 Mapper 生成的两种实际 SQL：无游标 type=ref、rows=40；有游标 type=range、rows=30，均使用 uk_message_conversation_seq，Backward index scan，游标分支另有 Using index condition，无 filesort。没有 FORCE INDEX、索引新增或迁移；这些结果只对应本次选择性夹具，未验收生产规模或大型会话负载。

最终真实 JDBC 超时：归属查询 5027 毫秒、消息查询 5049 毫秒，捕获 SQLTimeoutException 并返回 503；共享预算 5037 毫秒，JDBC timeout=[5,2]，不是每条查询重新给 5 秒。没有将该结果称为完整 HTTP 硬截止或物理网络故障验收。

V14 十表基线和结束行数均为 0（merchant、sys_user、product、orders、order_item、refund、conversation、agent_execution、chat_message、knowledge_document）；Redis DB 15 总键数 0→0，本轮命名空间无残留，每项也验证恢复。基线是本次观察值，不作为测试库必须为空的条件。自建消息/执行/会话按外键依赖精确清理，未操作负责人数据或 shop_pilot，不保留持久模拟经营数据。

最终静态核对：按完整构建日志实际运行的 31 个普通测试类、8 个真实测试类对应 XML 统计，未累计历史报告；Boot JAR 中 85 个生产类与本地编译结果逐字节一致，不含测试类。API 保留 28 个接口，67 个 JSON 示例均可解析；DATABASE.md 的全部 DDL 与 HEAD、V001 一致，仍为 10 表/122 字段/10 外键/38 CHECK。扫描 149 个仓库文件及 48 份报告/V14 日志，当前真实数据库/Redis 密码、私钥及报告中的原始 Token 输出命中均为 0；git diff --check 和新增文件空白/冲突标记检查通过。

V14 自动化完成后停止，等待负责人审核、ApiFox 人工验收及最终 Git 审核；本轮不暂存、提交或推送，不继续 V15/V16。仍未验证完整 HTTP 硬截止、大型会话生产负载、物理网络故障，以及未来真实流式聊天写入/中断恢复链路。

## V13 会话列表（2026-11-09）

开始时 main、HEAD 为已提交推送的 V12 `0e702af`，工作区干净。本轮仅实现 GET /api/v1/conversations，V14～V15 及 Python Agent 保持未实现；不执行 Git add/commit/push。

### 已冻结契约和执行流程

Query 仅 page（默认 1，范围 1～10000）、page_size（默认 20，范围 1～100）。使用与现有列表相同的 Integer.parseInt 行为，保留前导零、正号等既有合法形式；显式空串、空白、非法整数、溢出、超限均 400 PARAM_INVALID，不 trim、截断或修正。ReadRequest 拒绝未知/重复 Query、GET Body，包括 merchant_id/user_id/sort；GET 不设置 consumes 或要求空请求的 Content-Type。

RequestIdFilter → LoginAuthFilter → ConversationController → ConversationService → ConversationMapper。两个归属 ID 来自同一个可信 LoginPrincipal；商家之间、同商家不同用户之间均隔离，COUNT 与列表使用相同归属条件，伪造 Header 不改变范围。SYSTEM_ADMIN 为 403 MERCHANT_SCOPE_REQUIRED，停用用户/商家为 403 ACCOUNT_DISABLED，缺失/无效/过期/撤销 Token 为 401 AUTH_REQUIRED。

新增独立 REQUIRES_NEW、readOnly=true、REPEATABLE_READ 事务模板，保留 V12 原有写模板。一次 COUNT + 一次分页 SELECT 使用同一连接和快照，空列表及数据增加时仍固定两次业务 SQL，不含认证查询。两条 SQL 均绑定 merchant_id + user_id，LIMIT/OFFSET 参数绑定，offset 在 DTO 中按 (page-1L)*page_size 计算；固定 updated_at DESC、数值 id DESC，不拼接排序、不加锁、不关联消息或执行，无 N+1。不承诺不同分页请求之间快照相同。

HTTP 200、`ApiResponse<PageView<ConversationView>>`；data 为 items/page/page_size/total，ID 和 total 为十进制字符串，page/page_size 为 Number；每项仅 id/title/created_at/updated_at，title=null 保留，时间经 UTC TypeHandler 恢复后输出毫秒 UTC Z。没有消息的空会话正常返回；超出实际末页返回空 items、真实 total，保留请求页号。不增加消息数、摘要或执行状态，也不把 next_message_seq 当作消息数量。

### 超时和异常边界

数据库查询/独立只读事务预算 5 秒，调用方等待 10 秒。两个 Mapper 均 timeout=5，受事务剩余时间限制；Service 在操作边界及只读事务完成后检查单调时钟预算。数据库不可用、查询/事务超时为 503 DATA_SERVICE_UNAVAILABLE，认证 Redis 故障为 503 AUTH_STATE_UNAVAILABLE；未知程序错误保留 500 INTERNAL_ERROR，不使用统计接口的 504 TOOL_TIMEOUT。

这不是完整 HTTP 链路的 5 秒硬截止：认证、解析、连接池等待及阻塞中的提交/回滚不能据此保证硬取消；V12 已披露的写入和提交阶段限制保持，未声称本轮解决。

### 文件范围与测试方法

本轮新增 ConversationListQuery、ConversationListQueryTests、ConversationReadIT；扩展 ConversationController/Service/Mapper 及其三个测试类，同步 docs/API.md 至 v0.12、根 README 和本文，共 3 个新增、9 个修改文件。Conversation/ConversationView/PageView、V001、数据库文档、架构/需求、依赖及 Python 均不变。

现有 business-integration 自动纳入 *ReadIT，原 integration 已排除，POM 无须调整。真实测试固定 shop_pilot_auth_test、同名账号、UTC 会话、Redis DB 15；只创建自有随机商家/用户/会话及登录态，记录主键，按 ID/归属/唯一名称清理，Redis 只删除本次 Token 的 SHA-256 摘要键；不执行 V001、清库、关闭外键或 FLUSHDB/FLUSHALL，不生成经营数据。每项及全套核对十表行数、Redis 总键数及命名空间，保护人工数据。

```powershell
# 在 backend-java 下使用 JDK 17；本机已有缓存链用法见根 README。
mvn -o '-Dtest=Conversation*Tests' test
mvn -o -Pbusiness-integration '-Dit.test=ConversationReadIT' test-compile failsafe:integration-test failsafe:verify
mvn -o test
mvn -o verify -Pbusiness-integration
```

测试覆盖参数、空页、稳定排序、双归属 total/items、空会话、认证、精确 Token Key 不续期、独立只读事务、双连接并发快照、固定 SQL 次数、故障及真实 JDBC 超时；EXPLAIN 仅在自有会话夹具上检查现有索引。不停止共享 MySQL/Redis，故障用例采用注入，不据此声称已验证物理断网。

### 本轮实际验收结果

使用 JDK 17.0.18、Maven 3.9.15 和既有离线缓存，未安装依赖。以下最终执行的失败/错误/跳过均为 0：

| 检查 | 实际结果 | target 日志 |
|---|---|---|
| DTO 专项 | 32 项通过 | `v13-dto.log` |
| 会话普通专项 | Controller 55、Service 29、Mapper 4、DTO 32，合计 120 项，包含原 V12 用例 | `v13-special-unit.log` |
| V13 真实专项 | 28 项通过 | `v13-read-integration-final.log` |
| 全部普通测试 | 537 项通过，原 468 + 新增 69 | `v13-unit-final.log` |
| 完整 business-integration verify | 普通 537、真实 197 项，BUILD SUCCESS，耗时 4分05秒，生成可执行 Boot JAR | `v13-business-final.log` |
| 真实测试分组 | V13 28、V12 24、统计 75、认证 27、商家商品 17、订单 26；原 V01～V12 合计 169 项 | 同上及本轮对应 failsafe XML |

专项重复执行不累加为不同测试数。报告目录含历史 XML，最终统计只取本次日志实际运行的测试类；JAR 为 `target/backend-java-0.0.1-SNAPSHOT.jar`。V13 新增类通过现有 *ReadIT 规则发现，未启用可能连接开发库的通用 integration Profile。

首轮真实连接被当前执行环境网络权限阻止，在允许访问专用测试环境后重试；首轮业务测试仅执行计划断言失败，当时 40/41 条会话属于同一拥有者，优化器合理选择全表扫描。将执行计划用例调整为目标用户 40 条、自有其他商家 400 条临时会话后，保留原索引断言，专项及全套回归均通过；未修改生产 SQL、索引或降低断言。

最终 EXPLAIN：COUNT 为 ref，使用 uk_conversation_owner_id，rows=40、Using index；分页为 ref，使用 idx_conversation_owner_updated，rows=40、Backward index scan，无 filesort。这是该测试分布的实际计划，不承诺所有规模下均选相同索引，不据此宣称已完成大规模性能验收。

最终真实慢 SQL：COUNT 5040 毫秒、分页 5022 毫秒，捕获 SQLTimeoutException、返回 503；共享预算 5037 毫秒，JDBC timeout=[5,2]，证实未给第二条查询重新分配完整 5 秒。单次响应内 COUNT/列表保持同一快照，另一个连接在两查询间提交的新会话在下一次列表请求可见。正常、空列表及 100 条会话均为两次业务 SQL；Token 不续期检查固定为本次 tokenA 的 PREFIX+SHA256 Key，将 TTL 设为 120 秒后比较同一个 Key 的前后 PTTL，不随机扫描选择对象。

V13 十表基线和结束行数均为 0（merchant、sys_user、product、orders、order_item、refund、conversation、agent_execution、chat_message、knowledge_document），Redis DB 15 总键数 0→0，本轮命名空间无残留；每项也核对恢复。基线是本次执行观察值，不要求以后测试库必须为空。仅按本次记录的主键及归属清理，未操作人工数据、shop_pilot 或其他 Redis DB，未保留模拟经营数据。

最终静态检查：142 个仓库文件及 48 份报告/V13 日志中，当前真实数据库/Redis 密码与私钥命中 0，报告/日志中的原始 Token 输出命中 0；API 的 66 个 JSON 示例均可解析。按最终日志对应 XML 核对 30 个普通测试类和 7 个真实测试类，未累计历史报告。Boot JAR 中 80 个生产类与本地编译结果逐字节一致，含新 DTO、不含测试类；git diff --check 及新增文件空白/冲突标记检查通过。

负责人已确认 V13 ApiFox 全部通过，已以 `d40f2ef` 提交并推送 GitHub；本节自动化数字保留为 V13 历史记录。尚未验证物理断网、完整 HTTP 链路硬截止及大规模负载，V12 的已知提交阶段限制仍保留；本轮仅获准继续 V14，不扩大到 V15/V16。

## V12 创建会话（2026-11-09）

开发前确认 main、HEAD 为 V11 提交 `b6d40e4`，工作区干净。仅实现 POST /api/v1/conversations，V13～V15 和 Python Agent 未实现；下方各阶段的范围及测试数字保留为历史记录，不作为当前完成范围。

### 已冻结契约和执行流程

只接受 application/json 对象，{}、{"title":null}、字符串 title 合法。空 Body、JSON null/数组/标量、损坏 JSON、非字符串标题、未知字段和任意 Query 均为 400 PARAM_INVALID。Controller 不读取 Body 判空，不使用会拒绝非空 Body 的 ReadRequest.validate()；复用原 Jackson 未知字段拒绝及 StrictStringDeserializer，不改变全局 JSON 行为。

缺省或 null 标题保存 SQL NULL，其他标题使用 String.strip() 后以 codePointCount 校验 1～200，拒绝空白及超限，不截断、不生成默认标题、不增加其他字符限制。200 个 Emoji 是 200 码点/400 UTF-16 单元，不能使用 String.length() 直接校验。此规则不应用到用户名。

RequestIdFilter → LoginAuthFilter → ConversationController → ConversationService → ConversationMapper。merchant_id 和 user_id 来自同一个 LoginPrincipal，伪造的身份 Header 不参与归属；Body/Query 不接受身份字段。SYSTEM_ADMIN 仍为 403 MERCHANT_SCOPE_REQUIRED，停用仍为 403 ACCOUNT_DISABLED。

独立 REQUIRES_NEW 短写事务、readOnly=false：一次 INSERT 绑定 merchant_id/user_id/title，MySQL AUTO_INCREMENT 经 generated keys 回填可写 Conversation；省略 next_message_seq、created_at、updated_at，让数据库默认生成 1 和 UTC 时间。随后一次 SELECT 同时绑定 merchant_id/user_id/id 回读，使用现有 UtcInstantTypeHandler 恢复 Instant。事务提交成功且未超预算才返回 HTTP 201 和 ApiResponse。data 仅 id/title/created_at/updated_at，ID 字符串、title null 保留、时间毫秒 UTC Z。

不写 chat_message/agent_execution，不创建欢迎语或执行授权、不调用 Python/模型，没有新增状态。独立重复/并发 POST 即使标题相同也产生不同 ID；无幂等键、去重缓存或自动重试。提交可能已成功但响应失败，不能承诺会话未创建，也不能补偿删除已提交会话。

### 5 秒预算：实际约束与尚未实现的硬截止

正式要求为服务端总预算 5 秒、调用方等待 10 秒。写事务 timeout=5，两个 Mapper 都设置 timeout=5，Spring/MyBatis 将事务剩余时间应用到 JDBC Statement；Service 在入口使用 System.nanoTime，并在 SQL 边界和提交后检查预算，超预算不返回成功。数据库资源故障、SQL/事务超时、提交失败为 503 DATA_SERVICE_UNAVAILABLE；认证 Redis 故障为 503 AUTH_STATE_UNAVAILABLE；未知 SQL 实现/程序错误为 500 INTERNAL_ERROR，沿用现有错误信封，不使用统计接口 504。

**尚不能保证整个 HTTP 请求 5 秒内硬结束。** JDBC Statement 超时不等于 commit、rollback 或认证/请求解析/连接池等待的硬取消；单调时钟检查也不能打断正在阻塞的 JDBC 调用。提交之后检查超预算会返回 503，但会话可能已经提交；测试明确验证保留该记录、不重试。此限制不代表正式预算被降为候选，需负责人审阅；本轮没有更改全局连接配置或引入异步写入任务来掩盖限制。[Spring JDBC 事务超时说明](https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/jdbc/datasource/DataSourceTransactionManager.html)

### 文件及测试入口

仅新增 6 个生产文件、4 个测试文件，修改 4 个已授权文件。以下路径相对 backend-java：

| 类型 | 文件 | 职责 |
|---|---|---|
| 新增 | `src/main/java/com/shoppilot/backend/controller/ConversationController.java` | POST、JSON/Query 边界、可信身份、201 |
| 新增 | `src/main/java/com/shoppilot/backend/service/ConversationService.java` | 短写事务、预算及故障映射 |
| 新增 | `src/main/java/com/shoppilot/backend/mapper/ConversationMapper.java` | generated keys、绑定归属的 INSERT/SELECT |
| 新增 | `src/main/java/com/shoppilot/backend/entity/Conversation.java` | 可回填 ID 的七字段持久对象 |
| 新增 | `src/main/java/com/shoppilot/backend/dto/CreateConversationRequest.java` | JSON 字符串、strip/码点校验 |
| 新增 | `src/main/java/com/shoppilot/backend/vo/ConversationView.java` | 四字段字符串/null/UTC 输出 |
| 新增 | `src/test/java/com/shoppilot/backend/controller/ConversationControllerTests.java` | 请求/响应、权限、400/405/406/415/503/500 |
| 新增 | `src/test/java/com/shoppilot/backend/service/ConversationServiceTests.java` | DTO 边界、事务、主键、回读和提交故障 |
| 新增 | `src/test/java/com/shoppilot/backend/mapper/ConversationMapperTests.java` | 参数、主键、超时及 Maven Profile 匹配 |
| 新增 | `src/test/java/com/shoppilot/backend/persistence/ConversationCreateIT.java` | 真实写入/隔离/回滚/超时/清理 |
| 修改 | `pom.xml` | business-integration 纳入 ConversationCreateIT，通用 integration 排除，原规则保留 |
| 修改 | `../docs/API.md` | v0.11 正式契约及预算限制 |
| 修改 | `README.md`、`../README.md` | 状态及实际验证记录 |

沿用 JDK 17、现有 Maven 缓存和依赖。密码只从 AUTH_TEST_DB_PASSWORD/AUTH_TEST_REDIS_PASSWORD 环境变量读取，不在命令中传值。

```powershell
# 在 backend-java 下执行；-o 使用现有缓存，不新增或升级依赖。
mvn -o '-Dtest=ConversationServiceTests#request*' test
mvn -o -Dtest=ConversationMapperTests test
mvn -o -Dtest=ConversationServiceTests test
mvn -o -Dtest=ConversationControllerTests test
mvn -o -Pbusiness-integration '-Dit.test=ConversationCreateIT' test-compile failsafe:integration-test failsafe:verify
mvn -o test
mvn -o verify -Pbusiness-integration
```

DTO 专项 13 项是 ServiceTests 的子集，Mapper 3、Service 21、Controller 27，共新增普通测试 51 项，重复执行不累加。通用 integration 没有运行，以免旧连接探针访问开发库；Profile 测试静态核对原规则保留及新用例排除/纳入，实际专用执行确认新增类被运行。

真实测试固定并断言 shop_pilot_auth_test、同名账号、UTC 会话及 Redis DB 15。V12 用例只建自有随机商家/用户/空会话，不创建商品、订单或持久经营数据；原 V01～V11 回归沿用其既有临时夹具并完成清理。记录 generated keys，即使提交后失败也能按 ID/merchant_id/user_id 清理。用户按 ID/用户名/商家精确清理，Redis 只删登录所得摘要键，再核对本次 UUID 命名空间为空。每项及全套核对十表行数和 DB 15 总键数恢复，不执行 V001、清库、FLUSHDB/FLUSHALL 或关闭外键。

首轮修正了测试夹具必填 display_name、MyBatis 接口代理的测试包装和提交前故障注入类型，未删除测试或降低断言。事务内真实 Mapper 使用受 Spring 管理的 SqlSessionTemplate；提交前数据资源故障验证回滚，afterCommit 回调异常验证已提交行保留，均不等同于物理网络故障。真实 INSERT/SELECT 慢 SQL 使用仅测试拦截器中的 SLEEP，断言 SQLTimeoutException、503 和提前取消；另验证两条 SQL 共享剩余预算以及提交阶段无法硬取消的边界。

### 最终自动化验收

使用 JDK 17.0.18、Maven 3.9.15 和现有离线缓存。以下均为实际执行结果，失败/错误/跳过为 0：

| 检查 | 结果 | target 日志/报告 |
|---|---|---|
| DTO 专项 | 13 项通过，是 ServiceTests 子集 | `v12-dto.log` |
| Mapper / Service / Controller 专项 | 3 / 21 / 27 项通过 | `v12-Conversation*Tests.log` |
| V12 真实专项 | ConversationCreateIT 24 项通过 | `v12-create-integration.log` |
| 完整普通测试 | 468 项，原 417 + 新增 51 | `v12-unit-final.log` |
| 完整 business-integration verify | 普通 468、真实 169 项，BUILD SUCCESS，耗时 3分33秒 | `v12-business-final.log` |
| 真实分组 | V12 24、统计 75（V09 19/V10 28/V11 28）、认证 27、商家商品 17、订单 26 | failsafe XML/summary |

Boot JAR 为 `target/backend-java-0.0.1-SNAPSHOT.jar`。统计与旧业务用例保留；同一用例重复执行不增加总数。报告目录仍有历史 XML，必须按本轮实际运行类及日志核对，不能直接累计目录中所有旧报告。

最终真实验证：正常及数据量增加时每次仍一次 INSERT + 一次 SELECT；重复及两路并发同标题生成四个独立 ID；200 Emoji 正确存为 200 个数据库字符；两商家及同商家两用户隔离、缺失/失效/过期令牌、停用、管理员、Redis 故障均符合规则。数据库故障/回读失败/提交前资源异常回滚；afterCommit 故障返回 503 且保留单行，无重试，清理覆盖该行。

最终慢 SQL：INSERT 5027 毫秒、回读 5037 毫秒，均捕获真实 SQLTimeoutException，返回 503 而非 504，并回滚。先慢 INSERT 再慢 SELECT 的总耗时 5034 毫秒，JDBC timeout 为 [5,2]，证实共享事务剩余预算。提交前测试回调阻塞 5200 毫秒后，实际 5212 毫秒返回 503、数据库已提交一行，证明无法声称 5 秒硬取消提交；此为测试回调，不是物理网络故障。十表行数和 Redis 总键数恢复，V12 命名空间无残留。

最终检查：139 个仓库文件、47 份报告/V12 日志中，当前数据库/Redis 密码及原始 Token 输出命中 0，私钥命中 0；API 的 66 个 JSON 示例解析通过。JAR 内 79 个生产类与本地编译类一致，不含测试探针；git diff --check 与新增文件的空白/冲突标记检查通过。变更严格为授权的 10 个新增文件和 4 个修改文件，V001、DATABASE/ARCHITECTURE/REQUIREMENTS、原业务代码、配置和 Python 不变；POM 只有两条测试匹配规则新增。

负责人已确认 V12 四组 ApiFox 人工验收全部通过，V12 已以 `0e702af` 提交并推送 GitHub。尚未完成整条 HTTP 链路（特别是阻塞提交）的 5 秒硬截止，以及物理断网/提交网络超时验证；前者是已确认预算的实现限制，不以自动化全绿宣称完全满足，调用方 10 秒仍是客户端配置要求。本轮后续 V13 开发不改变这些已知边界，不进入 V14～V15。

## V11 成功退款统计（2026-11-08）

开发前核对 main、HEAD 为 V10 提交 `9ccab5b`，工作区干净。本轮只新增 `GET /api/v1/analytics/refund-summary`，不开发 V12、退款写入或内部 P04。下文 V09/V10 章节保留当时的未实现状态与测试记录，当前以本节为准。

### 实现与冻结契约

沿用 RequestIdFilter → LoginAuthFilter → AnalyticsController → AnalyticsService → AnalyticsMapper。商家只来自 LoginPrincipal.require(request).requireMerchantId()；Query/Header/Body 不决定租户，SYSTEM_ADMIN 返回 403 MERCHANT_SCOPE_REQUIRED。仅允许 time_zone/start_time/end_time，未知/重复参数、merchant_id、top_n、page/page_size、GET Body 均拒绝，不改变 V09/V10 白名单。

StatisticsQuery 文件保持不变，默认七个完整上海自然日、不含今天，默认单次 Clock 锚点，显式区间不读取 Clock；继承成对带偏移时间、毫秒精度、[start,end)、366 天及绝对日期范围。UTC TypeHandler 和连接配置不变，不使用系统默认时区。

SUCCEEDED_AT 只统计可信商家 status='SUCCEEDED'、succeeded_at 在区间内的 refund。一次业务 SELECT 同时 COALESCE(SUM(amount),0.00)、COUNT(*)、COUNT(DISTINCT order_id)，不 JOIN、不 GROUP BY、不对金额 DISTINCT、不对时间列使用函数。跨期支付、本期成功退款和支付后取消订单的退款均计入，不修改支付事实，也不把期间销售额减退款称为净收入。

RefundTotals 使用 BigDecimal/BigInteger/BigInteger。金额复用原 money() 方法固定两位字符串、计数为整数字符串，不经过浮点或按单行金额上限截断。data 严格只有 interval/currency/basis/refund_amount/refund_count/refunded_order_count/has_data；CNY、SUCCEEDED_AT 固定，has_data=refund_count>0。空数据 HTTP 200、"0.00"/"0"/"0"/false，失败不能伪装为空。真实 CHECK(amount>0) 保持；零金额计数存在性仅用模拟投影单元测试。

复用 AnalyticsService.read() 的独立只读 REPEATABLE_READ/REQUIRES_NEW、5 秒事务及 Mapper timeout=5。沿用 400 PARAM_INVALID、401 AUTH_REQUIRED、403 ACCOUNT_DISABLED/MERCHANT_SCOPE_REQUIRED、503 AUTH_STATE_UNAVAILABLE/DATA_SERVICE_UNAVAILABLE、504 TOOL_TIMEOUT 和未知错误 500 INTERNAL_ERROR。

### 文件清单

以下路径相对 backend-java；新增 1 个文件，修改 12 个文件。

| 状态 | 文件 | 原因 |
|---|---|---|
| 新增 | `src/main/java/com/shoppilot/backend/vo/RefundSummaryView.java` | 七字段退款统计响应 |
| 修改 | `src/main/java/com/shoppilot/backend/controller/AnalyticsController.java` | V11 路由、白名单和可信身份 |
| 修改 | `src/main/java/com/shoppilot/backend/service/AnalyticsService.java` | 复用事务、格式化及异常映射 |
| 修改 | `src/main/java/com/shoppilot/backend/mapper/AnalyticsMapper.java` | RefundTotals 和单表一次聚合 |
| 修改 | `src/test/java/com/shoppilot/backend/controller/AnalyticsControllerTests.java` | V11 正式契约，替换 404，保留 V09/V10 和 405/406 |
| 修改 | `src/test/java/com/shoppilot/backend/service/AnalyticsServiceTests.java` | 精度、存在性、事务和故障 |
| 修改 | `src/test/java/com/shoppilot/backend/mapper/AnalyticsMapperTests.java` | 参数绑定、单表范围及 5 秒预算 |
| 修改 | `src/test/java/com/shoppilot/backend/persistence/AnalyticsReadIT.java` | V11 真实用例及独立延迟探针 |
| 修改 | `../docs/API.md` | v0.10 正式契约，移除 V11 口径未确认 409 |
| 修改 | `../docs/DATABASE.md`、`../docs/ARCHITECTURE.md` | 仅修正直接冲突的统计待确认描述，DDL/服务边界不变 |
| 修改 | `README.md`、`../README.md` | 当前实现状态和真实验收记录 |

### 实际执行与结果

使用 JDK 17.0.18、Maven 3.9.15 和现有缓存依赖，无新增依赖。普通测试 `mvn -B test` 成功；专项命令首次遇到本机 Maven 缓存写权限问题，改用离线模式后，受限网络尝试在建连前被系统拒绝，未创建夹具。随后按已授权专用目标运行真实测试并成功；不把前置失败记录当成通过。

```powershell
# 在 backend-java 下执行；凭据仅通过 AUTH_TEST_DB_PASSWORD/AUTH_TEST_REDIS_PASSWORD 环境变量提供。
# 本机使用已有 JDK 17，以下 -o 要求依赖已缓存，不安装或升级依赖。
mvn -B test
mvn -o -B -Pbusiness-integration '-Dit.test=AnalyticsReadIT#refund*' test-compile failsafe:integration-test failsafe:verify
mvn -o -B verify -Pbusiness-integration
```

| 验证 | 实际结果 | target 日志 |
|---|---|---|
| 普通测试 | 417 项（原 397 + 本轮 20），失败/错误/跳过 0 | `v11-unit.log` |
| V11 专项真实测试 | 28 项通过，失败/错误/跳过 0 | `v11-refund-integration.log` |
| 完整业务 verify | 普通 417 项、真实 145 项，全部通过，BUILD SUCCESS | `v11-business-final.log` |
| 真实分组 | V11 28、V10 28、V09 19、认证 27、商家商品 17、订单 26 | surefire/failsafe XML |

最终构建生成 `target/backend-java-0.0.1-SNAPSHOT.jar`。AnalyticsReadIT 的 V11 方法以 refund 开头，共 28 个测试实例；V10 为 top 开头 28 项，其余 V09 19 项，重复执行不累加为不同测试。surefire-reports 中保留了旧 ProfileConfigurationTests 的 7 项 XML，本次未运行该类；417 以本轮日志及其实际运行类 XML 核对，不把旧报告累加，也不删除历史报告。

实测 20.00 单笔、两笔相同 20.00 跨日仍合计 40.00/2笔/1单、0.01+0.02=0.03/2笔/2单，以及两个足额支付订单的最大退款合计 19999999999.98。跨期支付及支付后取消订单的退款加入基线后得到 57.00/4笔/3单；PROCESSING/FAILED 排除。正常、空数据及 25 笔退款均一次业务 SELECT，加入订单明细不改变统计，不出现 N+1。查询计数不包含认证、夹具及 EXPLAIN。

V11 专用慢查询探针只匹配 refundSummary，在原 WHERE 后追加测试用 SLEEP(10)，先确认存在成功退款记录，不依赖 GROUP BY，也不进入生产 SQL/JAR。最终真实执行 5088 毫秒后返回 HTTP 504 TOOL_TIMEOUT、data=null，连接随后 SELECT 1 可用；V09/V10 原慢查询探针保持，回归通过。数据库/Redis 503 使用测试替身注入，不宣称已停止共享服务、模拟物理断网或验证重启恢复。

### 执行计划、清理及剩余边界

EXPLAIN FORMAT=JSON 使用真实 MappedStatement/BoundSql 和参数处理器。当前小夹具：refund 别名 r，access_type=ref，key=uk_refund_merchant_no，使用 merchant_id 前缀，估算扫描 4 行、过滤后 1 行；query_cost=0.90、read_cost=0.50、eval_cost=0.10。idx_refund_merchant_success 在 possible_keys 中，未被本次小样本选中；不强制索引、不加索引。JSON 未单列 COUNT(DISTINCT order_id) 的去重耗时/成本，不能从总估算成本虚构独立去重指标。统计索引缺 amount，查询不是完整覆盖索引；大商家长区间扫描、回表及去重性能仍需后续负载验证。

真实测试固定并核验 shop_pilot_auth_test、同名账号、UTC 会话、十张表及 Redis DB 15。夹具有真实订单外键及支付事实，金额/累计退款和申请成功时间满足约束；按本次 ID/商家/UUID 范围依次清理，外键始终启用，不使用 FLUSHDB/FLUSHALL。每项及全套检查十张表行数、DB 15 键数恢复，本轮命名空间无残留。没有连接 shop_pilot 或操作 Redis DB 14/0，没有持久经营数据。Token 使用确定性摘要键缩短到 120 秒后检查 PTTL，不续期；订单与退款快照查询前后完全一致。

最终扫描仓库 129 个文件、39 份报告及 V11 日志，当前数据库/Redis 密码命中 0，报告/日志中的原始 Token 输出命中 0；API 的 66 个 JSON 示例解析通过。git diff --check 和新增 VO 的空白/冲突标记检查通过，V001、POM、StatisticsQuery、主配置、需求文档及 Python 不变，DATABASE 的 SQL 代码块与 HEAD 相同。无 V11 开发阻塞；大规模性能与人工 ApiFox 验收不作为已执行结果。V09/V10 保持不变，本轮停止等待审核，不提交、不推送、不进入 V12。

## V10 商品销量排行（2026-11-08）

开发前重新确认分支 main、HEAD 为已提交 V09 的 `91ba45f`，工作区干净。本轮仅新增 `GET /api/v1/analytics/top-products`，不实现 V11，不生成持久模拟经营数据，不提交或推送。使用既有 auth-integration 专用连接，只读核对 MySQL 8.0.46 的 orders/order_item/product 实际字段与索引，均符合 V001；没有连接 shop_pilot、改表或关闭外键。

### 已确认契约与执行链路

请求链路复用 RequestIdFilter → LoginAuthFilter → AnalyticsController → AnalyticsService → AnalyticsMapper。租户仅来自 LoginPrincipal.require(request).requireMerchantId()，不相信 Query/Header/Body 的身份。V10 独立白名单仅为 time_zone/start_time/end_time/top_n；V09 原白名单不变，仍拒绝 top_n。未知/重复 Query、GET Body、limit/page_size 等别名及非法值均为 400 PARAM_INVALID，不静默修正。

TopProductsQuery 组合原 StatisticsQuery，top_n 省略为 10、范围 1～50；使用 ASCII 数字解析，不 trim 或接受小数/符号/注入文本。StatisticsQuery 文件保持逐字节不变，完整继承默认七个完整上海自然日、不含今天、一次 Clock 锚点、显式成对偏移时间、毫秒精度、左闭右开、366×24 小时和已确认的 1970～3001 技术范围。显式区间不读 Clock。V10 不按日分组，SQL 不需要 CONVERT_TZ；UTC 参数仍由既有 TypeHandler 处理。

正式口径 PAID_AT_GROSS_QUANTITY：paid_at 非空且落在区间内的订单连接原始明细，SUM(quantity)，不按当前订单 status 或 paid_amount>0 过滤，零金额支付和支付后取消保留件数，退款不扣减，不 JOIN refund。同商品跨订单/多行以及相同数量的不同明细均累计，不 SUM DISTINCT，不按历史商品名分组。

Mapper 先按 merchant_id/product_id 聚合、按 quantity DESC/product_id 数值 ASC 取 Top N，再 LEFT JOIN 当前 product.name；最终再次明确排序。订单、明细与商品分别绑定可信 merchant_id，关联同时含商家与订单/商品 ID，LIMIT 也绑定参数。正常及空结果均一次业务 SELECT；商品数增加不会按商品另发查询。下架不排除，改名后展示当前名称，V08 仍返回历史快照。

聚合 record 为 TopProductRow(Long productId, String productName, BigDecimal quantity)，通过 toBigIntegerExact().toString() 输出件数，不经过 Integer、float/double。Service 按结果位置生成连续 rank=1…N，不扩展并列项。当前商品不存在或名称为 null/空串/空白时，整次 500 INTERNAL_ERROR、data=null，不丢弃、不回退历史名称、不返回部分榜单；缺失关联仅用模拟测试，不破坏真实外键。

data 严格为 interval/basis/top_n/has_data/items，复用 StatisticsIntervalView；basis 固定 PAID_AT_GROSS_QUANTITY。top_n/rank 为 Number，product_id/quantity 为十进制字符串，名称取当前值，不返回 currency。没有商品成交时 HTTP 200、has_data=false、items=[]，其余字段保留；有支付订单但无明细也是空排行，不补到 N 项。

AnalyticsService 仅提取私有 read(Supplier<T>) 共享原事务执行和异常映射，不增加 Service 层或基础设施。沿用独立 readOnly=true、REPEATABLE_READ、REQUIRES_NEW、5 秒事务预算及 Mapper 5 秒 JDBC 超时；超时 504 TOOL_TIMEOUT，资源暂不可用 503 DATA_SERVICE_UNAVAILABLE，关联异常 500 INTERNAL_ERROR。认证 Filter 的 401/403/503、V09 SQL/时间解析/金额口径/响应及原异常语义保持。

### 完整文件清单

以下路径相对 backend-java；新增 3 个文件，修改 10 个文件，无依赖、配置或数据库文件变更。

| 状态 | 文件 | 本轮内容 |
|---|---|---|
| 新增 | `src/main/java/com/shoppilot/backend/dto/TopProductsQuery.java` | 组合既有时间区间及 top_n 校验 |
| 新增 | `src/main/java/com/shoppilot/backend/vo/TopProductsView.java` | 严格排行响应与内嵌 Item |
| 新增 | `src/test/java/com/shoppilot/backend/dto/TopProductsQueryTests.java` | Top N、单次锚点及时间规则继承 |
| 修改 | `src/main/java/com/shoppilot/backend/controller/AnalyticsController.java` | 新增 V10 路由和独立白名单 |
| 修改 | `src/main/java/com/shoppilot/backend/service/AnalyticsService.java` | 排行组装、关联校验、最小私有事务方法提取 |
| 修改 | `src/main/java/com/shoppilot/backend/mapper/AnalyticsMapper.java` | 一次三表聚合、投影与超时 |
| 修改 | `src/test/java/com/shoppilot/backend/controller/AnalyticsControllerTests.java` | V10 契约/错误测试；替换旧 V10=404，保留 V11=404 与 V09 405/406 |
| 修改 | `src/test/java/com/shoppilot/backend/service/AnalyticsServiceTests.java` | 连续排名、精确件数、空结果及 500/503/504 |
| 修改 | `src/test/java/com/shoppilot/backend/mapper/AnalyticsMapperTests.java` | 全部绑定、租户条件、排序及 LIMIT 位置 |
| 修改 | `src/test/java/com/shoppilot/backend/persistence/AnalyticsReadIT.java` | 新增 V10 真实用例和独立临时夹具，原 V09 用例保留 |
| 修改 | `../docs/API.md` | v0.9，仅冻结 V10 及相关共享说明，V09/V11 接口正文不变 |
| 修改 | `README.md` | 本节实现、文件、运行、验证及限制 |
| 修改 | `../README.md` | 当前实现范围及最新结果 |

### 实际测试与构建

使用 JDK 17、既有 Maven 及缓存，实际命令附加 `-B -ntp -o`，没有安装或升级依赖。测试密码仅来自 AUTH_TEST_DB_PASSWORD/AUTH_TEST_REDIS_PASSWORD，可选 Redis 用户名来自 AUTH_TEST_REDIS_USERNAME。

```powershell
mvn test
mvn verify -Pbusiness-integration -Dit.test=AnalyticsReadIT
mvn verify -Pbusiness-integration
```

| 验证 | 实际结果 | target 下日志 |
|---|---|---|
| 普通测试 | 397 项（原 352 + 本轮 45），失败/错误/跳过均为 0 | `v10-unit-initial.log` |
| 统计真实测试 | AnalyticsReadIT 47 项，V10 28 项 + 原 V09 19 项，全部通过 | `v10-analytics-initial.log` |
| 完整 business-integration verify | 普通 397 项、真实 117 项（V10 28、V09 19、认证 27、商家商品 17、订单 26），全部通过，BUILD SUCCESS，Boot JAR 构建完成 | `v10-business-final.log` |

报告仍在 surefire-reports/failsafe-reports。V10 用例方法以 top 开头，可从 AnalyticsReadIT XML 区分 28 项新用例与 19 项 V09 回归；重复运行不累加为不同测试数量。原 V09 业务断言保留；旧 V10=404 断言按授权替换为正式契约测试，V11=404、V09 拒绝 top_n 和 405/406 断言保留。

临时独立商家夹具按任务构造 O1=P1 2件/P2 1件/P1另行3件，O2=P1 4件，支付后取消 O3=P1 1件，未支付 O4=P1 100件，零金额支付 O5=P3 1件，并给 O1 建多笔退款。实测 P1=10、P2=1、P3=1，新增退款不改变结果；夹具不改变原 V09 商家的金额与断言，也不作为持久演示数据。

其他真实用例覆盖当前改名/下架与 V08 历史快照、不同商家相同 SKU/名称、Top N 缺省及 1/10/50、55 个商品的稳定数值排序、空结果/支付无明细、非法/重复/未知参数与 GET Body、默认时间及上海跨日毫秒边界、1970/3001 端点、两个最大无符号数量累计 8589934590、身份/角色/停用/撤销与 Redis/数据故障。关联缺失用模拟投影，不关闭外键；5 秒超时则在仅测试的 SQL 中注入 SLEEP(10)，最终完整回归观测约 5031 毫秒后取消，返回 504 且连接可继续 SELECT 1，不是仅模拟超时异常。

测试探针实际确认正常、空结果及增加到 55 个商品均一次业务 SELECT，REPEATABLE_READ、只读、autoCommit=false、JDBC timeout 1～5 秒（受事务剩余时间限制）。外层 READ_COMMITTED 未提交改名不会泄露给独立排行读取，返回后外层状态恢复并回滚。Token TTL 用 PREFIX+SHA256(tokenA) 确定性键核对，不续期，不从 SCAN 随机选键。

### 实际执行计划、清理与边界

EXPLAIN FORMAT=JSON 直接取实际 MappedStatement/BoundSql 并复用参数处理器，没有另写一份不同 SQL。最终小夹具计划为：

| 对象 | access_type | key | 估算每次扫描行数 |
|---|---|---|---|
| orders 别名 o | ref | uk_orders_merchant_id | 5 |
| order_item 别名 oi | ref | uk_item_order_line，merchant_id/order_id | 1 |
| product 别名 p | eq_ref | PRIMARY，并保留商家条件 | 1 |
| Top N 派生结果 t | ALL | 无 | 2 |

idx_orders_merchant_paid 在候选索引中，小样本实际选择商家索引；派生结果有物化、临时聚合及排序。t 的 ALL 是扫描小型派生结果，不能解释为全库订单扫描。LIMIT 仅限制输出，不把输入工作量限制为 50；未做大规模压测、不强行新增索引或修改 V001。

真实测试固定为 shop_pilot_auth_test、同名测试账号、Redis DB 15。所有新增夹具记录自有 ID/商家范围，沿用 refund → order_item → orders → product → sys_user → merchant 精确清理；Redis 只清理 UUID 前缀，不执行 FLUSHDB/FLUSHALL。每项及全套结束均检查十张表行数、DB 15 键数恢复且命名空间无残留。未连接 shop_pilot，未改真实外键、表结构、开发数据或 Redis 其他 DB。

敏感信息扫描覆盖仓库 128 个文件及 74 份测试报告/V10 日志，当前数据库/Redis 密码和报告原始 Token 命中均为 0。git diff --check 及新增文件空白/冲突标记检查通过，最终再核对受保护文件与文档一致性。V10 无未解决的开发阻塞；人工 ApiFox 验收与大规模性能验证不属于本轮已执行结果。完成后停止，等待审核，不提交、不推送、不进入 V11。

以下为此前阶段历史记录，其中旧的 V10 未实现状态与测试数量仅代表当时范围，当前以本节为准。

## V09 销售额与支付订单统计（2026-11-08）

本轮基于 `main` 的 `c2f329a`，开始时工作区干净，仅新增 `GET /api/v1/analytics/sales-summary`。V10/V11 无路由、空方法或预实现，不创建持久演示数据，不新增依赖、缓存、定时任务、数据库字段或表。既有认证、订单、商家商品、V001、POM、冻结需求/架构/数据库文档及 Python 保持不变，不提交或推送。

### 前置时区验证与开发者补充确认

开发前发现默认环境指向 shop_pilot，但任务同时禁止连接该库。开发者明确允许以既有 auth-integration 的 shop_pilot_auth_test 连接作为前置验证例外；本轮没有连接 shop_pilot。任何代码修改前，已按该配置的连接参数执行指定只读 CONVERT_TZ 查询，返回 `2026-11-08 08:00:00`，符合预期。随后 Spring 真实测试再次核验相同结果、实际连接数据库及 UTC 会话，不修改全局时区或安装时区数据。

另一次只读核验确认 MySQL 为 8.0.46。其 CONVERT_TZ 对 `1970-01-01 00:00:00.000` 与 `3001-01-19 00:00:00.000` 原样返回，支持范围内的首秒和末毫秒能正确转换。开发者据此补充确认：start_time >= `1970-01-01T00:00:01.000Z`，end_time <= `3001-01-19T00:00:00.000Z`（右端排除）；超出返回 400 PARAM_INVALID，防止接受请求后分错业务日。

### 请求、统计与实现方式

time_zone 必填且严格为 Asia/Shanghai。start_time/end_time 必须同时提供或同时省略，省略时使用现有 Clock Bean，只读取一次锚点，由 Java ZoneId 计算上海日期 D 的 [D-7 天零点, D 零点)，分别转为 UTC Instant；不含今天。显式区间保留原边界，须带偏移或 Z，小数秒最多三位，额外尾零同样拒绝，不 trim、不截断。要求 start < end，按 UTC 两端的实际时长最多 366×24 小时，并遵守已补充确认的绝对日期范围。

Controller 复用 LoginAuthFilter、LoginPrincipal.require(request).requireMerchantId()、ReadRequest、ApiResponse 和 RequestId。只接收 start_time/end_time/time_zone，未知或重复 Query、GET Body、merchant_id/role/basis/top_n 等均为 400；伪造商家 Header 不参与范围选择。缺失/无效/撤销 Token 为 401，停用用户/商家为 403 ACCOUNT_DISABLED，SYSTEM_ADMIN 为 403 MERCHANT_SCOPE_REQUIRED，Redis 不可用为 503 AUTH_STATE_UNAVAILABLE。

AnalyticsMapper 只有一条绑定 merchant_id 和 UTC 区间的 orders 聚合 SELECT：以 paid_at 判断事实及归期，SUM(paid_amount)、COUNT(*)，按 DATE(CONVERT_TZ(paid_at, '+00:00', 'Asia/Shanghai')) 分组。WHERE 的 paid_at 不套函数，不 JOIN order_item/refund，不使用当前订单 status、paid_amount > 0 或 SUM(DISTINCT 金额)。退款、完成、支付后取消不扣原销售；零金额支付计一单。Instant 参数复用已有 UtcInstantTypeHandler，未新增或修改时间映射。

SQL 返回小型 DailySales record：LocalDate 日期、BigDecimal 金额、BigInteger 计数。Java 从同一次查询精确累加总额和总计数，按上海日期补齐所有与区间相交的自然日，部分日期只统计区间事实；end 正好是上海零点时不包含该日期。没有支付记录时金额/计数为 "0.00"/"0"、has_data=false，仍补日期；只有零金额支付时 has_data=true。命名时区失效导致 NULL 日期时返回数据服务错误，不丢弃后伪装成零数据。

响应严格沿用 interval/currency/basis/sales_amount/paid_order_count/has_data/daily，basis 固定 PAID_AT_GROSS，currency 固定 CNY。金额为两位小数字符串，计数为十进制字符串，interval 时间点为毫秒 UTC Z，business_date 为上海 YYYY-MM-DD。DECIMAL 快照只有精确加总，不需中间舍入，输出补足两位、不转浮点、不按单行 DECIMAL(12,2) 上限截断；需要舍入的其他计算仍按已冻结 HALF_UP，但不在本轮增加。

AnalyticsService 新建统计专用 TransactionTemplate：readOnly=true、REPEATABLE_READ、REQUIRES_NEW、timeout=5。Mapper 同时声明 JDBC 查询 timeout=5；不引用或改变认证写事务。QueryTimeoutException/TransactionTimedOutException 映射 504 TOOL_TIMEOUT，连接/资源暂不可用为 503 DATA_SERVICE_UNAVAILABLE，未知程序错误仍由既有全局处理返回 500，不能将所有数据库错误都称为超时。三个统计接口未来可共用这组组件，本轮不创建无用占位方法。

### 本轮完整变更清单

路径相对 backend-java；新增 11 个 Java 文件，修改 3 份文档，无依赖或配置文件变更。

| 状态 | 文件 | 职责 |
|---|---|---|
| 新增 | `src/main/java/com/shoppilot/backend/controller/AnalyticsController.java` | V09 路由、请求检查、Clock 及可信商家 |
| 新增 | `src/main/java/com/shoppilot/backend/dto/StatisticsQuery.java` | 默认/显式区间、毫秒、时区、366 天及绝对日期范围校验 |
| 新增 | `src/main/java/com/shoppilot/backend/mapper/AnalyticsMapper.java` | 单表聚合、精确 record 投影、5 秒 JDBC 超时 |
| 新增 | `src/main/java/com/shoppilot/backend/service/AnalyticsService.java` | 独立只读事务、单次结果总计、daily 补零及 503/504 |
| 新增 | `src/main/java/com/shoppilot/backend/vo/StatisticsIntervalView.java` | interval 的 UTC Z、上海标签与边界 |
| 新增 | `src/main/java/com/shoppilot/backend/vo/SalesSummaryView.java` | V09 公开响应及内嵌 daily record |
| 新增 | `src/test/java/com/shoppilot/backend/dto/StatisticsQueryTests.java` | 单次锚点、偏移/精度/区间和转换范围边界 |
| 新增 | `src/test/java/com/shoppilot/backend/mapper/AnalyticsMapperTests.java` | 真实 BoundSql、租户和时间绑定、无 JOIN、5 秒配置 |
| 新增 | `src/test/java/com/shoppilot/backend/service/AnalyticsServiceTests.java` | 总计、补零、精度、事务、504/503 与程序异常 |
| 新增 | `src/test/java/com/shoppilot/backend/controller/AnalyticsControllerTests.java` | 契约、身份、错误信封与未开放 V10/V11 |
| 新增 | `src/test/java/com/shoppilot/backend/persistence/AnalyticsReadIT.java` | 真实查询、权限、SQL 超时、执行计划、事务与精确清理；内嵌探针仅用于测试 |
| 修改 | `../docs/API.md` | v0.8，正式落实 V09 确认规则，保留 V10/V11 其他审核状态 |
| 修改 | `README.md` | 本节实现、验证及变更说明，保留历史记录 |
| 修改 | `../README.md` | 当前实现范围与最新验收结果 |

### 实际测试、执行计划及清理

使用 JDK 17 和现有缓存离线运行，实际命令附加 `-B -ntp -o`，未下载或升级依赖：

```powershell
mvn test
mvn verify -Pbusiness-integration -Dit.test=AnalyticsReadIT
mvn verify -Pbusiness-integration
mvn verify -Pauth-integration
```

| 验证 | 实际结果 | target 下日志 |
|---|---|---|
| 首轮普通测试 | 352 项（原 308 + 新增 44），失败/错误/跳过均 0 | `v09-unit-initial.log` |
| 首轮 V09 真实测试 | 16 项全部通过；随后增加技术边界和历史夏令时 3 项 | `v09-integration-initial.log` |
| 完整 business-integration verify | 普通 352 项、真实 89 项（V09 19、订单 26、商家商品 17、认证 27），全部通过，BUILD SUCCESS | `v09-business-final.log` |
| 独立认证回归及最终 verify | 普通 352 项、真实认证 27 项，全部通过，Boot JAR 已构建 | `v09-auth-final.log` |

报告目录仍为 surefire-reports / failsafe-reports；后执行 Profile 会覆盖汇总，因此业务 89 项与独立认证 27 项以上述对应日志为准，不重复累加。本轮未跳过测试，未改动既有测试。

真实验证包括默认区间、零金额支付/无数据、退款与取消保留原额、相同金额不去重、多明细及多退款不乘倍、起止毫秒边界、上海跨日/部分日期补齐、聚合超出单行金额上限、双商家同订单号隔离、Token 与角色/停用、精确摘要键 TTL 不续期。另验证了转换技术范围首秒/末毫秒，以及 1991 年上海夏令时：不能用固定 +08:00 代替命名时区。

测试内 MyBatis 探针实际确认一次业务 SELECT、REPEATABLE_READ、只读、autoCommit=false 和 JDBC timeout 在 1～5 秒内（受剩余事务预算限制），排除认证及夹具 SQL。外层 READ_COMMITTED 写事务未提交变更时，统计读取独立已提交快照，之后外层变更仍在，最后回滚；认证写事务未改动。

真实 SQL 超时不是仅抛出模拟异常：仅在测试的 BoundSql 中注入 SLEEP(10)，保留生产绑定条件和超时配置，MySQL 查询约 5108 毫秒后被驱动取消，公开接口返回 504 TOOL_TIMEOUT、data=null，之后连接还能执行 SELECT 1。此延迟代码不进入应用 JAR。其他数据库/Redis 故障使用异常注入，未停机或断网。

安全取得的 EXPLAIN：type=ref，possible_keys 包含 idx_orders_merchant_paid，实际 key=uk_orders_merchant_id，估算 rows=7，Extra=Using where; Using temporary; Using filesort。这是临时小夹具下的实际选择，不声称强制使用支付索引或已完成大数据性能验收；没有新增索引或修改 V001。

真实测试固定使用 192.168.82.100 的 shop_pilot_auth_test、同名测试账号及 Redis DB 15，密码只来自 AUTH_TEST_DB_PASSWORD/AUTH_TEST_REDIS_PASSWORD，可选 Redis 用户名使用 AUTH_TEST_REDIS_USERNAME，不回退开发库。按本次自有 ID/商家 ID/唯一用户名和代码依次清理退款、明细、订单、商品、用户和商家；Redis 只清理本次 UUID 前缀，不执行 FLUSHDB/FLUSHALL。各项结束及全套结束均确认十张表行数、DB 15 总键数恢复且命名空间无残留，不创建持久演示数据。

敏感信息检查覆盖仓库 125 个文件及 73 份测试日志/报告，当前数据库/Redis 密码命中为 0，报告原始 Token 命中为 0。git diff --check 及新增文件空白/冲突标记检查通过；实际变更范围在最终交付再次核对。V09 无未解决的阻塞问题；大规模执行计划与负载测试尚未开展，不作为本轮性能承诺。完成后停止，不进入 V10。

以下为此前阶段历史记录，旧的“未实现统计”描述及旧测试数量仅代表当时状态，以本节为准。

## 订单只读 API V07～V08（2026-11-08）

本轮在已提交的商家商品接口基线 `5779672` 上新增 V07 `GET /api/v1/orders` 与 V08 `GET /api/v1/orders/{order_id}`，开始时工作区干净。开发者已确认本节所列查询规则，协议同步到 `../docs/API.md` v0.7；不新增订单写入、统计、退款操作、公开注册、内部 Agent 或前端功能。没有新增依赖、修改 POM、V001 或数据库结构，也未改已有认证与商品商家生产代码及测试。不自动提交或推送。

### 请求、身份与数据格式

V07：page 默认 1、范围 1～10000；page_size 默认 20、范围 1～100；order_no 提供时须为 1～64 个 ASCII 字符，空字符串非法，原值区分大小写精确匹配，不 trim。status 可选 CREATED/PAID/COMPLETED/CANCELLED。ordered_start/end 必须同时提供或同时省略，明确带偏移或 Z，小数秒最多三位，额外尾零也拒绝，不截断；转为 UTC Instant 后按 ordered_at 左闭右开过滤，要求 start < end，不筛 paid_at、不附加统计候选跨度。筛选按 AND 组合，固定 created_at DESC、id DESC。未知/重复 Query、伪造 merchant_id、GET Body、非法 ID 或参数均为 400 PARAM_INVALID。复用 PageView，total 为字符串，空页成功返回 []。

Controller 只从 `LoginPrincipal.require(request).requireMerchantId()` 取租户，复用现有 Bearer 认证、ApiResponse、RequestId、异常处理和 UtcInstantTypeHandler。同商家的不同用户共享订单；不能用客户端 merchant_id 或当前 user_id 决定订单归属。SYSTEM_ADMIN 无商家范围时为 403 MERCHANT_SCOPE_REQUIRED；缺失/失效 Token 为 401 AUTH_REQUIRED；用户/商家停用为 403 ACCOUNT_DISABLED；Redis 失败为 503 AUTH_STATE_UNAVAILABLE，数据库暂不可用、事务连接失败或超时为 503 DATA_SERVICE_UNAVAILABLE。未知程序错误仍交由既有全局处理，不把所有错误改成 503。

V08 只返回 order/items/refunds。明细按 line_no ASC，退款不做成功状态筛选，返回 PROCESSING/SUCCEEDED/FAILED，按 requested_at ASC、id ASC；没有子记录时返回 []。商品名称、单价、数量和行金额全部读取 order_item 历史快照，不关联当前 product、不返回当前 SKU，不重算单价乘数量、订单合计或退款净额。原支付金额/时间保持，包括零金额支付及支付后取消。金额用 BigDecimal，输出固定两位 CNY 字符串，不经浮点数；ID 为十进制字符串，时间用 Instant 并输出毫秒 UTC Z，可空时间/退款原因保留 null。line_no、quantity 已确认 Java Long、JSON Number，支持 INT UNSIGNED 上限 4294967295。

### 关键 SQL、事务与查询次数

OrderMapper 全部为绑定参数的 SELECT，共五条：

| 查询 | 强制范围及排序 | 每次接口调用 |
|---|---|---|
| count | merchant_id + 同一组可选订单筛选 | V07 一次 |
| findPage | 同上；created_at DESC、id DESC；绑定 LIMIT/OFFSET | V07 一次 |
| findById | merchant_id + order_id | V08 一次 |
| findItems | merchant_id + order_id；line_no ASC | V08 订单可见后一次 |
| findRefunds | merchant_id + order_id；requested_at ASC、id ASC | V08 订单可见后一次 |

V07 包括空列表固定两次；V08 正常固定三次，不存在/跨商家统一 404 且仅一次，不继续访问子表。没有集合 JOIN、逐条商品查询、动态排序列、`${}` 或写 SQL；不会因子记录增加产生 N+1。

**订单号尾空格修正**：真实用例复现了 ascii_bin 的普通等号比较将 `ORD ` 匹配为 `ORD`，不满足已确认的原值精确匹配。[MySQL 官方说明](https://dev.mysql.com/doc/refman/8.0/en/charset-binary-collations.html)区分了字符排序规则的尾空格语义与二进制字符串比较。因此保留绑定的 `order_no = ?` 用于索引候选定位，再加 `CAST(order_no AS BINARY) = CAST(? AS BINARY)` 按字节核对，确保大小写和尾空格都精确，不改数据、不 trim、不改 V001。订单号含注入文本仍只作为参数。

OrderService 内部新建订单专用 TransactionTemplate，显式 readOnly=true、REPEATABLE_READ、REQUIRES_NEW：每次列表/详情的所有查询与映射处于同一独立事务、同一连接、autoCommit=false。若调用方已有写事务或不同隔离级别，先挂起，再创建订单只读事务，结束后恢复外层事务；不引用、不调整 AuthService 的事务模板。此选择保证查询不会加入潜在写事务；嵌套调用需要连接池提供独立连接，不用于长时间处理、网络调用或 Agent 执行。普通一致性 SELECT 不使用 FOR UPDATE。单次请求共享快照，不承诺不同请求共享快照。[InnoDB REPEATABLE_READ 说明](https://dev.mysql.com/doc/refman/8.0/en/innodb-transaction-isolation-levels.html)

### 完整文件清单与职责

以下路径相对 backend-java；本轮共新增 17 个 Java 文件、修改 3 份文档，没有删除文件。

| 状态 | 文件 | 职责 |
|---|---|---|
| 新增 | `src/main/java/com/shoppilot/backend/dto/OrderListQuery.java` | 分页、订单号、状态和时间成对校验，归一 UTC |
| 新增 | `src/main/java/com/shoppilot/backend/entity/Order.java` | orders 只读行映射 |
| 新增 | `src/main/java/com/shoppilot/backend/entity/OrderItem.java` | order_item 历史快照及 Long 无符号整数映射 |
| 新增 | `src/main/java/com/shoppilot/backend/entity/Refund.java` | refund 原始事实映射 |
| 新增 | `src/main/java/com/shoppilot/backend/vo/OrderView.java` | 订单公开字段、字符串 ID/金额及 UTC 时间映射 |
| 新增 | `src/main/java/com/shoppilot/backend/vo/OrderItemView.java` | 历史明细公开字段，整数 Number 与金额字符串 |
| 新增 | `src/main/java/com/shoppilot/backend/vo/RefundView.java` | 全部退款状态及可空字段映射 |
| 新增 | `src/main/java/com/shoppilot/backend/vo/OrderDetailView.java` | order/items/refunds 三部分详情 |
| 新增 | `src/main/java/com/shoppilot/backend/mapper/OrderMapper.java` | 五条商家隔离、参数化、固定排序查询 |
| 新增 | `src/main/java/com/shoppilot/backend/service/OrderService.java` | 独立只读快照事务、可见性检查、组装及数据故障映射 |
| 新增 | `src/main/java/com/shoppilot/backend/controller/OrderController.java` | 两个只读路由、可信身份及请求协议检查 |
| 新增 | `src/test/java/com/shoppilot/backend/dto/OrderListQueryTests.java` | 分页/ASCII/状态/时间边界及非法值 |
| 新增 | `src/test/java/com/shoppilot/backend/mapper/OrderMapperTests.java` | BoundSql 租户条件、绑定参数、固定排序与无 JOIN |
| 新增 | `src/test/java/com/shoppilot/backend/service/OrderServiceTests.java` | 事务配置及提交/回滚、快照映射、404/503、调用次数 |
| 新增 | `src/test/java/com/shoppilot/backend/controller/OrderControllerTests.java` | JSON 类型、信封、身份权限与非法 HTTP 输入 |
| 新增 | `src/test/java/com/shoppilot/backend/persistence/OrderQueryProbe.java` | 仅测试的 MyBatis 拦截器，记录订单查询次数/连接/隔离级别/只读状态；不进入应用 JAR |
| 新增 | `src/test/java/com/shoppilot/backend/persistence/OrderReadIT.java` | 真实认证与订单查询、SQL 次数、并发快照、事务隔离及精确清理 |
| 修改 | `README.md` | 本节开发、类职责、运行验证及变更记录 |
| 修改 | `../docs/API.md` | 仅同步本轮确认的 V07～V08 契约、映射与待确认项边界 |
| 修改 | `../README.md` | 当前 V01～V08 实现范围与最新测试记录 |

### 实际测试、清理与构建结果

使用 JDK 17、现有 Maven 3.9.15 和本机已有依赖缓存；执行时加 `-B -ntp -o`，没有安装/升级依赖。运行目录为 backend-java：

```powershell
mvn test
mvn verify -Pbusiness-integration
mvn verify -Pauth-integration
mvn package
```

| 验证 | 实际结果 | 日志（target 下） |
|---|---|---|
| 普通测试 | 308 项，原 241 项 + 新增 67 项，失败/错误/跳过均 0 | `order-unit-initial.log`、`order-final-package.log` |
| business-integration | 普通 308 项 + 真实 70 项（OrderReadIT 26、MerchantProductReadIT 17、AuthLoginIT 24、AuthRedisIT 3），全部通过 | `order-business-final.log` |
| 独立 auth-integration 回归 | 普通 308 项 + 真实认证 27 项，全部通过 | `order-auth-regression.log` |
| 最终 package | 未跳过测试，再次通过普通 308 项并完成 Boot JAR 打包，BUILD SUCCESS | `order-final-package.log` |

重复执行不累加为不同测试数量；报告目录为 surefire-reports / failsafe-reports。后执行的 Profile 会覆盖 failsafe 汇总，因此业务 70 项与独立认证 27 项分别以上述最终日志为准，不把旧报告再次累加。首个订单号尾空格用例曾复现失败，修正后由最终 70 项真实测试完整覆盖；没有跳过或降低该断言。

真实 OrderReadIT 通过现有 business-integration 的 `*ReadIT` 规则自动纳入，不改 Maven Profile。启动前固定并核对目标为 `192.168.82.100:3306/shop_pilot_auth_test`、专用同名账号、UTC 会话、原十张表，以及 `192.168.82.100:6379` 的 Redis DB 15。本轮真实测试不连接 shop_pilot，不操作 Redis DB 14/0。密码仅从环境变量 AUTH_TEST_DB_PASSWORD/AUTH_TEST_REDIS_PASSWORD 提供，可选 Redis 用户名从 AUTH_TEST_REDIS_USERNAME 提供；不写入仓库、命令参数或报告。

SQL 次数由测试源码中的 MyBatis 拦截器实际记录，仅统计 OrderMapper 的查询，排除认证及 JDBC 夹具/清理；同时断言同一连接、REPEATABLE_READ、readOnly=true、autoCommit=false。实测列表 2 次、详情 3 次、不可见订单 1 次；增加到 102 条明细及 103 条退款后仍为 3 次。

真实一致性用例覆盖：（1）COUNT 后另一连接新增并提交，当前页仍保持原 5 条及 total=5，下一请求才见 6 条；（2）订单查询后另一连接完成订单并新增退款，当前详情仍读原状态和 3 条退款，下一请求才见新状态和 4 条；（3）外层 READ_COMMITTED 写事务存在未提交变更时，订单服务仍独立只读 RR 并读取已提交快照，完成后外层事务和变更恢复，最后回滚。不是仅检查注解或源码。

安全/协议用例包括双商家相同订单号、跨商家列表隔离/详情 404、同商家其他用户读取、SYSTEM_ADMIN 拒绝、用户/商家停用、伪造租户、SQL 注入、未知/重复参数、GET Body、四种状态、偏移及毫秒边界、空集合、零金额支付、取消订单原支付事实、DECIMAL 上界、历史商品被改名调价下架、存储行金额与乘积不同、4294967295 无溢出。Redis/数据库故障采用注入，验证 503 且不返回部分成功；不停止共享服务，也不声称验证了物理断网或数据库进程故障。

夹具只在专用库中创建，按已记录的自有 ID、merchant_id 及唯一用户名/商家代码核对，依次清理 refund → order_item → orders → product → sys_user → merchant。Redis 只清理本次 UUID 命名空间，不执行 FLUSHDB/FLUSHALL，不用随机 SCAN 结果验证 TTL。每项结束及全套结束均断言十张表行数恢复、DB 15 总键数恢复、命名空间无残留，均已通过；原有商家商品确定性 Token TTL 测试亦回归通过。

最终构建后已检查 Git Diff 和空白错误；实际密码及原始 Bearer Token 扫描覆盖 65 份测试日志/报告，命中均为 0。仓库 114 个文件中实际密码命中为 0；一处 Token 格式命中位于未改动的 LoginAuthFilterTests 非法输入样本，经核对是重复字符构成的合成测试值，不是真实登录令牌。新文件和文档不包含真实凭据。V001、依赖、认证模块、已有业务代码/测试、冻结架构/数据库/需求文档及 Python 均保持不变。尚无阻塞 V07～V08 的未决问题；统计政策、订单写入及大量子记录独立分页仍属后续阶段，不在本轮扩展。完成后停止，等待人工审查，不提交或推送。

以下章节为此前阶段历史记录，其中“未开发 V07/V08”和测试数量只描述当时范围，当前状态以本节为准。

## 商家与商品只读 API（2026-11-08）

认证模块已由开发者提交为 `d8e9ea4`，本轮不重复提交。当前新增 V04 `GET /api/v1/merchants/me`、V05 `GET /api/v1/products`、V06 `GET /api/v1/products/{product_id}`，沿用 Bearer 认证、LoginPrincipal、ApiResponse、RequestId 和已有错误处理。未开发 V07/V08、Python、前端或内部 Agent 工具接口，未改 V001、数据库结构、技术依赖或其余冻结业务规则。

Controller 从可信 LoginPrincipal 取得 Long merchant_id，不接收客户端租户。SYSTEM_ADMIN 返回 403 MERCHANT_SCOPE_REQUIRED；停用账户或商家由现有认证拒绝，V04 读取商家时也检查当前状态。商品计数、分页和详情每条 SQL 均含 merchant_id 绑定条件；不存在与跨商家商品统一 404 RESOURCE_NOT_FOUND。数据库暂不可用或查询超时沿用 503 DATA_SERVICE_UNAVAILABLE，不回显原始异常。

开发者已确认 V05：page 默认 1、范围 1～10000；page_size 默认 20、范围 1～100。keyword 最长 128 个 Unicode 码点，空字符串视为不筛选，其他值不 trim；LIKE 使用 `!` 作为显式转义符，百分号、下划线和转义符按字面匹配，反斜线也是普通字面字符。sku 提供时为 1～64 个 ASCII 字符，区分大小写精确匹配；status 仅 ON_SALE/OFF_SHELF。三个筛选按 AND 组合，固定 created_at DESC、id DESC；未知或重复 Query、非法值及 GET Body 均返回 400 PARAM_INVALID。未传 status 时不附加状态筛选，不增加库存、分类或任意排序参数。API.md 只将 V05 的这些已确认事项落地，其他接口的建议容量不自动冻结。

Entity 使用 Long ID、BigDecimal 金额和 Instant 时间；MyBatis 复用 UtcInstantTypeHandler。VO 显式输出字符串 ID、两位 CNY 金额及毫秒 UTC Z 时间。价格只格式化已有快照，不经浮点、不重新计算或舍入。列表返回 items/page/page_size/字符串 total；空结果正常成功。Mapper 全部使用参数绑定，不拼接客户输入，不新增缓存或业务写入。

新增 Maven `business-integration` Profile，只运行 `Auth*IT` 和 `*ReadIT`，同时回归认证；原 `integration` Profile 排除两类测试，防止原连接探针的开发库配置承载测试写入。`auth-integration` Profile 保持原有范围。不要同时启用原 integration 与新的专用测试 Profile。新真实测试复用 Spring `auth-integration` 专用连接配置，并以动态属性固定 `shop_pilot_auth_test`、同名测试账号、Redis DB 15；不向 shop_pilot 或其他 Redis DB 回退。测试密码仍只来自 AUTH_TEST_DB_PASSWORD/AUTH_TEST_REDIS_PASSWORD。

```powershell
# 使用 JDK 17；普通测试不需要真实 MySQL/Redis。
mvn test
# 密码已注入环境变量后，验证全部普通测试、认证和商家商品真实测试并构建。
mvn verify -Pbusiness-integration
```

最终验证：普通测试 241 项（原 191 项加本轮 50 项）；真实测试 44 项（商家商品 17 项、认证 27 项），失败/错误/跳过均为 0，Maven 构建成功。覆盖双商家相同 SKU、组合筛选、特殊字符字面匹配、分页及时间相同的 ID 排序、空列表、零价格与 DECIMAL 上界、UTC、SQL 注入文本、跨商家 404、角色限制、数据库故障和只读快照。原认证测试保留。首轮 Service 测试夹具重设已抛异常的 Mockito 桩时出错，改用 doReturn 后先通过该组 7 项，再重跑全套通过。

真实测试只写本次随机商家、用户、商品夹具及登录态；按自身 ID/商家 ID/唯一名称精确清理，Redis 只扫描本次 UUID 前缀，不执行 FLUSHDB/FLUSHALL。不连接 shop_pilot，不操作 Redis DB 14/0。每项结束及全套结束都检查十张测试表行数、Redis DB 15 总键数恢复且命名空间无残留；读取接口不更新业务快照、不续期令牌。故障用例采用注入，不停止共享服务。日志为 `target/read-api-verify-final.log`，报告为 surefire-reports 与 failsafe-reports；统计以本次执行为准，不累加目录中旧报告。

本轮完整文件清单（相对 backend-java，另列 API 文档）：

| 状态 | 文件 |
|---|---|
| 修改 | `pom.xml`、`README.md` |
| 修改 | `src/main/java/com/shoppilot/backend/common/auth/LoginPrincipal.java` |
| 修改 | `../docs/API.md`（仅本轮确认的 V05 参数） |
| 修改 | `../README.md`（同步当前实现范围和测试记录） |
| 新增 | `src/main/java/com/shoppilot/backend/common/web/ReadRequest.java` |
| 新增 | `src/main/java/com/shoppilot/backend/controller/MerchantController.java` |
| 新增 | `src/main/java/com/shoppilot/backend/controller/ProductController.java` |
| 新增 | `src/main/java/com/shoppilot/backend/dto/ProductListQuery.java` |
| 新增 | `src/main/java/com/shoppilot/backend/entity/Merchant.java` |
| 新增 | `src/main/java/com/shoppilot/backend/entity/Product.java` |
| 新增 | `src/main/java/com/shoppilot/backend/mapper/MerchantMapper.java` |
| 新增 | `src/main/java/com/shoppilot/backend/mapper/ProductMapper.java` |
| 新增 | `src/main/java/com/shoppilot/backend/service/MerchantService.java` |
| 新增 | `src/main/java/com/shoppilot/backend/service/ProductService.java` |
| 新增 | `src/main/java/com/shoppilot/backend/vo/MerchantView.java` |
| 新增 | `src/main/java/com/shoppilot/backend/vo/ProductView.java` |
| 新增 | `src/main/java/com/shoppilot/backend/vo/PageView.java` |
| 新增 | `src/test/java/com/shoppilot/backend/dto/ProductListQueryTests.java` |
| 新增 | `src/test/java/com/shoppilot/backend/controller/MerchantProductControllerTests.java` |
| 新增 | `src/test/java/com/shoppilot/backend/mapper/ProductMapperTests.java` |
| 新增 | `src/test/java/com/shoppilot/backend/service/MerchantProductServiceTests.java` |
| 新增 | `src/test/java/com/shoppilot/backend/persistence/MerchantProductReadIT.java` |

以下为此前阶段的历史记录，当前已实现范围与本节一致。

## 第三天：认证第二批（2026-11-07）

`RequestIdFilter` 先执行，随后 `LoginAuthFilter` 保护 `/api/v1`。只有登录路径允许匿名；Actuator 保留原始协议。`/internal/v1` 使用另一套服务认证，不接受本 Filter 的用户身份，本轮没有实现内部接口。Filter 使用现有 Spring Framework 7 的 [OncePerRequestFilter](https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/web/filter/OncePerRequestFilter.html)，不引入安全过滤链或额外依赖。

请求链路：单个 Authorization Header → 校验 Bearer 和现有 32 字节随机 Token 的规范 Base64 URL-safe 编码 → SHA-256 摘要键 → Redis 原子检查正 TTL（不超过两小时）与登录态 → 校验会话结构 → 按用户 ID 查询 MySQL 当前身份 → 校验 ACTIVE 用户/商家及角色、商家归属与会话一致 → 再确认会话未在数据库查询期间撤销或过期 → 绑定不可变 LoginPrincipal。读取不续期，也不更新 last_login_at。MyBatis 身份查询不读取 password_hash，Controller 只返回既有 UserView。

LoginPrincipal 只放在当前 HttpServletRequest 属性中，Filter 在 finally 中清理；不使用 ThreadLocal、静态用户状态或客户端自报身份。异步任务必须显式捕获已核验的不可变身份，再按相应业务要求重查权限，不假定请求属性或身份自动跨线程。当前不新增 SSE/Agent 业务。

缺少、格式非法、过期、撤销或身份快照不一致返回 401 AUTH_REQUIRED；已登录用户/商家停用返回 403 ACCOUNT_DISABLED；系统管理员可有 NULL merchant_id 并访问 /users/me，其余商家接口返回 403 MERCHANT_SCOPE_REQUIRED。Redis 不可用返回 503 AUTH_STATE_UNAVAILABLE，MySQL 身份查询暂不可用返回 503 DATA_SERVICE_UNAVAILABLE；Filter 错误复用 ApiErrorWriter 的五字段信封、RequestId 和 401 Bearer 挑战头。已提交响应不被改写，原 MVC 异常处理、SSE 和文件协议保留。

`POST /api/v1/auth/logout` 与 `GET /api/v1/users/me` 均拒绝 Query 和非空 Body。开发者已确认幂等退出：只校验 Bearer 格式，然后删除当前摘要键；键已不存在仍返回 `{"logged_out":true}`。它不依赖用户仍启用，不续期、不遍历其他设备；删除结果未知或异常返回 503，不能调用尽力补偿方法来冒充退出成功。

新增实现为 `common/auth/{BearerTokens,LoginPrincipal,LoginAuthFilter}`、`service/LoginAuthenticationService`、`controller/UserController`、`vo/LogoutResponse`；扩展 AuthController、LoginSessionService 和 SysUserMapper。原基础设施 MVC 测试仅增加模拟认证夹具，保留全部原断言。新增 LoginAuthFilterTests、LoginAuthenticationServiceTests、AuthenticatedEndpointsTests，扩展 LoginSessionServiceTests 与 AuthLoginIT。

最终 `mvn verify -Pauth-integration` 成功：普通测试 191 项、真实集成测试 27 项（AuthLoginIT 24 项、AuthRedisIT 3 项），失败/错误/跳过均为 0；包括原有普通 131 项及首批真实 13 项。测试固定连接 `shop_pilot_auth_test`、专用同名账号和 Redis DB 15，不连接 shop_pilot，不操作 Redis DB 14 或 DB 0。测试只删除本次 UUID 命名空间及自身 ID/名称同时匹配的商家和账号；十张测试表行数和 DB 15 总键数均恢复，命名空间无残留。Redis、数据库故障使用注入验证，不停止共享服务，也不据此声称已验收物理断网或进程故障。

首轮有一个过期样本使用本机绝对时间，未能确保 Redis 键已到期；改为 Redis 相对过期、限时确认键已消失后，再断言 401。最终用例保留完整断言，无跳过。运行日志为 `target/auth2-verify-final.log`，最终普通回归日志为 `target/auth2-regression-final.log`；报告目录仍为 surefire-reports 和 failsafe-reports。密码只经测试环境变量传入，不写入命令参数或仓库。

```powershell
# JDK 17；真实测试密码须通过 AUTH_TEST_DB_PASSWORD、AUTH_TEST_REDIS_PASSWORD 注入。
mvn test
mvn verify -Pauth-integration
```

以下章节保留此前阶段的实现记录；旧的未实现状态和首次环境阻塞以本节结果为准。

## 依赖与包结构

- 保持 JDK 17、Spring Boot 4.1.2 和已有测试依赖。
- 锁定 `org.mybatis.spring.boot:mybatis-spring-boot-starter:4.1.0`，匹配 Boot 4.1；其传递依赖提供 JDBC Starter 和 HikariCP，不重复声明连接池或引入 MyBatis-Plus。[官方发布记录](https://github.com/mybatis/spring-boot-starter/releases/tag/mybatis-spring-boot-4.1.0)
- `com.mysql:mysql-connector-j` 为 runtime 依赖，版本由现有 Boot BOM 管理；当前受管版本为 Connector/J 9.7.0、HikariCP 7.0.2。驱动版本不等同于 MySQL 服务端版本，不因此升级服务端。
- Surefire/Failsafe 版本均沿用 Boot 管理的 3.5.6，Failsafe 仅在 Maven `integration` Profile 中启用。
- 登录核心新增 spring-security-crypto 7.1.2 和 spring-boot-starter-data-redis 4.1.2；后者使用 Spring Data Redis 4.1.2、Lettuce 7.5.2.RELEASE，全部跟随现有 Boot BOM，不引入完整 Spring Security Web 过滤链或 JWT。认证写入使用单独 auth-integration Profile。

```text
src/main/java/com/shoppilot/backend/
  common/                         原有响应、异常及 Web 基础设施
    mybatis/UtcInstantTypeHandler.java
  config/MyBatisConfig.java       扫描带 @Mapper 的持久层接口
  mapper/                         后续业务 Mapper 的统一包，本轮无业务 Mapper
src/test/java/com/shoppilot/backend/
  config/PersistenceConfigurationTests.java
  common/mybatis/UtcInstantTypeHandlerTests.java
  mapper/DatabaseProbeMapper.java 测试专用只读探针，不进入应用 JAR
  persistence/MySqlConnectionIT.java
  persistence/UtcInstantMappingIT.java
src/test/resources/application-unit.properties
```

保留原分层：Mapper 负责参数化 SQL 和映射，业务与商家权限校验仍由后续 Service 负责；Controller 不直接调用数据库。启用下划线到驼峰映射和下节的 Instant 类型转换，不创建十张表的 Entity 或业务 Mapper，也不提前加入业务 SQL。连接时区与字段类型转换分别实现、分别验证。

## Instant 与 DATETIME(3) 的明确转换

业务时间点仍使用 Instant。JDBC 边界的 LocalDateTime 仅用于承载约定为 UTC 的数据库字面值，不替代业务模型的 Instant：

| 方向 | 明确操作 | 例子 |
|---|---|---|
| 写入 | Instant 经 LocalDateTime.ofInstant(value, ZoneOffset.UTC) 转为 UTC 字面值，再由 PreparedStatement.setObject 绑定 | 2026-11-05T02:00:00.123Z → 数据库值 2026-11-05 02:00:00.123 |
| 读取 | ResultSet.getObject(..., LocalDateTime.class) 取得无时区字段，显式 toInstant(ZoneOffset.UTC) | 数据库值 2026-11-05 02:00:00.123 → 2026-11-05T02:00:00.123Z |

实现为 `common.mybatis.UtcInstantTypeHandler`，通过 `mybatis.type-handlers-package` 注册，覆盖 Instant 的 TIMESTAMP JDBC 类型码及未声明 JDBC 类型的映射。MySQL DATETIME 使用 JDBC TIMESTAMP 类型码，不表示改为 MySQL TIMESTAMP 列。类型注册另有装配测试，避免只写转换类却未被 MyBatis 采用。

处理器不使用 ZoneId.systemDefault()、Timestamp.valueOf()/toLocalDateTime()、默认 getTimestamp()/setTimestamp() 或字符串追加 Z；不要求先改变 JVM 默认时区才能转换正确。连接/服务端 UTC 仍是默认值和其他 SQL 的环境前提，不能用它代替上述字段转换。[MyBatis 原 InstantTypeHandler](https://github.com/mybatis/mybatis-3/blob/mybatis-3.5.19/src/main/java/org/apache/ibatis/type/InstantTypeHandler.java)、[Connector/J 时间处理](https://dev.mysql.com/doc/connector-j/en/connector-j-connp-props-datetime-types-processing.html)

2026-11-06 开发者另行确认：**拒绝超过毫秒精度的值**。写入前检查 Instant 纳秒部分必须能被 1,000,000 整除，否则抛出 SQLException 并停止参数绑定，不截断、不四舍五入、不交给数据库隐式处理；读取时遇到超精度值同样拒绝。SQL NULL 仍返回 null。该基础设施异常不新增业务错误码；外部请求格式仍由 API 参数校验负责。

Instant.now() 不保证毫秒精度，未来创建业务时间时须使用毫秒精度时钟或已有的合法毫秒时间点；不能通过处理器静默修正不合法输入。本轮不添加业务时钟、实体或写入接口。

单元测试分别验证写入 UTC 字面值、三个 JDBC 读取重载、NULL 和超精度拒绝，并改变 JVM 默认时区；真实数据库测试分别检查绑定后的原始 LocalDateTime、固定 DATETIME(3) 读取、回环及 NULL/超精度。仅比较回环相等可能掩盖双向抵消的偏移，因此单向检查也必须通过。真实查询只使用 SELECT CAST(... AS DATETIME(3))，不创建临时表、不向现有十张表写入；这验证参数绑定和 SQL 类型回读，不宣称已做业务表 INSERT/SELECT 持久化测试。

## 环境变量与连接池

运行时必须提供 `DB_HOST`、`DB_PORT`、`DB_NAME`、`DB_USERNAME`、`DB_PASSWORD`；非敏感目标值见 `.env.example`。该文件只是模板，Spring Boot 不自动加载 .env，不加入额外加载依赖。不要将密码放进 JDBC URL、Git 文件、命令行参数或日志。

在 PowerShell 中进入 backend-java，使用 JDK 17，并设置当前进程变量：

```powershell
$env:JAVA_HOME = 'D:\Java\jdk-17'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
# DB_HOST 由独立开发环境显式提供，禁止沿用历史 VM
$env:DB_PORT = '3306'
$env:DB_NAME = 'shop_pilot'
$env:DB_USERNAME = 'shop_pilot'

# 已在 Windows 用户级配置密码时，仅注入当前子进程，不输出其值。
$env:DB_PASSWORD = [Environment]::GetEnvironmentVariable('DB_PASSWORD', 'User')
```

如果尚未配置密码，可在本机交互读取，仅放入当前进程：

```powershell
$databaseSecret = Read-Host 'MySQL password' -AsSecureString
$env:DB_PASSWORD = [System.Net.NetworkCredential]::new('', $databaseSecret).Password
```

标准 DataSource 自动配置使用 HikariCP。首版最大 5 条连接、最小空闲 1 条，获取连接和驱动建立连接超时均为 5 秒。驱动 `connectionTimeZone=UTC`、`forceConnectionTimeZoneToSession=true` 配合 Hikari `connection-init-sql=SET time_zone = '+00:00'`，对每条新物理连接及其替换连接初始化 UTC，不依赖某次手动设置。[Connector/J 时间选项](https://dev.mysql.com/doc/connector-j/en/connector-j-connp-props-datetime-types-processing.html)

服务端全局 UTC 是已冻结的部署前提；本轮不修改虚拟机或 MySQL 全局设置。DATETIME(3) 不携带时区，现有业务快照和时间语义保持。`spring.sql.init.mode=never` 禁止启动时执行 schema/data SQL；没有接入 Flyway/Liquibase，也不会自动运行 V001。

## 测试与启动

```powershell
mvn test
mvn verify -Pintegration
mvn spring-boot:run
```

- `mvn test`：Surefire 激活仅存在于测试资源的 `unit` Spring Profile，使用不可用的本地占位地址，关闭数据库健康探针，Hikari 不打开连接；无需数据库或凭据。保留全部原有测试，并验证 MyBatis 装配和扫描。打包 JAR 不包含此配置或测试 Mapper。
- `mvn verify -Pintegration`：先运行普通测试，再由 Failsafe 运行基础设施 IT，排除专用业务写入类；集成测试激活 `integration` Spring Profile，以测试资源固定 shop_pilot_auth_test、专用账号及 UTC，密码仅取 AUTH_TEST_DB_PASSWORD，保留数据库健康检查。缺少环境或数据库不可达时应失败，不静默跳过。
- 集成测试通过 MyBatis 执行 `SELECT 1`、`SELECT DATABASE()`、`SELECT @@session.time_zone`、`SHOW TABLES`，断言数据库为 shop_pilot_auth_test、会话为 +00:00、十张表名称正确；对固定表名白名单执行 `SELECT * ... LIMIT 0` 核对 V002 后 123 列（执行表严格 23 列）并确认 SELECT 权限，不读取业务行。
- 同时借用两条连接确认物理连接 ID 不同且都是 UTC；软驱逐后再次验证替换连接也是 UTC。测试只驱逐自身应用连接池，不修改数据库数据或全局配置。
- 集成测试启动真实随机端口 Web 服务，验证 `/actuator/health` 原生响应为 HTTP 200/UP。正常运行仍使用现有端口 8080，不新增业务或探针 Controller。

测试报告分别位于 `target/surefire-reports/`、`target/failsafe-reports/`。若本机单一 Maven 缓存缺少已有插件，可沿用根 README 中的缓存链方式，不修改全局 Maven 设置。

## 数据源接入验证记录（历史）

以下只保留 2026-11-06 的授权与运行证据，不是当前测试目标；本轮只连接专用测试库，不连接 shop_pilot。

2026-11-06，使用 JDK 17.0.18、Maven 3.9.15，实际结果：

- 普通 `test`：41 项通过，失败/错误/跳过均为 0；包括原有 40 项及新增的无数据库装配测试。该轮没有向进程提供数据库凭据，验证了默认测试的隔离。
- `verify -Pintegration`：41 项普通测试及 3 项真实 MySQL 集成测试通过，失败/错误/跳过均为 0，BUILD SUCCESS。
- 已连接指定的 shop_pilot；四条探针 SQL、十张表的只读权限/122 列、不同物理连接及软驱逐后的替换连接 UTC 检查均通过。未获取业务数据行、未修改表或数据。
- 集成测试的完整 Web 服务及打包 JAR 独立启动均通过，原生 `/actuator/health` 返回 HTTP 200/UP；独立启动使用临时随机端口，验证完成后已停止该进程。
- 依赖树确认 MyBatis Starter 4.1.0、MyBatis 3.5.19、MyBatis-Spring 4.1.0、Connector/J 9.7.0、HikariCP 7.0.2；没有重复连接池、MyBatis-Plus 或 JDK 升级。JAR 不包含测试探针和 unit 配置。
- 新增注释统一为简体中文后，离线执行 `package -DskipTests` 重新生成 JAR 成功；该次仅刷新注释和资源，没有重复运行测试，上述 41/3 项为此前实际测试结果。

日志位于 `target/persistence-unit.log`、`target/persistence-integration.log`、`target/persistence-dependency-tree.log`、`target/persistence-startup.log` 和 `target/persistence-final-package.log`；独立启动结果另在 `target/persistence-startup-result.json`。这些文件和 Maven 缓存均由现有规则忽略，不提交凭据或构建产物。

数据源阶段曾因没有业务 Mapper 出现“No MyBatis mapper was found”提示；当前已新增 SysUserMapper。测试专用 Mapper 不进入 JAR。服务端全局 UTC 仍是部署配置前提，未修改全局时区；真实业务写入须在专用测试环境验证。

## UTC 类型转换补充验证记录

2026-11-06，在上述基础设施上补充 UtcInstantTypeHandler 和毫秒精度拒绝策略，没有新增依赖。普通 `mvn test` 实际为 52 项通过，失败/错误/跳过均为 0；以下数据库验证分别启动新的 Maven 测试 JVM，避免复用驱动缓存的默认时区：

| JVM 默认时区 | 普通测试 | MySQL 集成测试 | 结果 |
|---|---|---|---|
| UTC | 全部 52 项 | 全部 9 项，包含原 3 项和转换专项 6 项 | 全部通过，BUILD SUCCESS |
| Asia/Shanghai | 类型处理器与注册专项 12 项 | 转换专项 6 项 | 全部通过，BUILD SUCCESS |
| America/New_York | 类型处理器与注册专项 12 项 | 转换专项 6 项 | 全部通过，BUILD SUCCESS |

默认 unit 测试仍不需要数据库。完整验证与另外两组专项验证命令为：

```powershell
mvn verify -Pintegration -Duser.timezone=UTC
mvn verify -Pintegration -Duser.timezone=Asia/Shanghai -Dtest=UtcInstantTypeHandlerTests,PersistenceConfigurationTests -Dit.test=UtcInstantMappingIT
mvn verify -Pintegration -Duser.timezone=America/New_York -Dtest=UtcInstantTypeHandlerTests,PersistenceConfigurationTests -Dit.test=UtcInstantMappingIT
```

真实 MyBatis/Connector/J 查询分别验证：Instant 绑定后数据库收到的 UTC 年月日时分秒/毫秒、固定 DATETIME(3) 的 UTC 恢复、两个毫秒样本回读、NULL 和超精度拒绝。并检查类型处理器确已注册；不使用业务表写入或新建表来演示，不将这些只读验证描述为业务持久化验收。

日志为 `target/utc-mapping-unit.log`、`target/utc-mapping-utc.log`、`target/utc-mapping-shanghai.log`、`target/utc-mapping-new-york.log`。分组 XML 报告归档到 `target/utc-mapping-reports/{utc,shanghai,new-york}/`，记录实际 JVM 时区；默认 surefire/failsafe 目录可能保留上次运行的其他报告，复核本轮矩阵时应以分组归档和对应日志为准。三组 verify 均完成构建，JAR 包含处理器、不包含测试 Mapper 或 unit 配置。

## 登录核心：第一批

2026-11-06 已确认随机 Bearer Token、两小时有效、多设备独立登录及 SHA-256 摘要存储。该确认取代 API 历史文档中“7200 秒仍待确认”的状态，但不改动接口字段或其他业务规则。仅实现 `POST /api/v1/auth/login`，尚无认证 Filter、退出或当前用户接口；令牌消费与撤销接口属于后续批次。

新增代码按层组织：

- `controller/AuthController`：仅登录入口、拒绝额外 Query，返回既有 ApiResponse。
- `dto/LoginRequest`、`common/validation`、`common/web/StrictStringDeserializer`：校验原始用户名、原始密码最多 72 UTF-8 字节及 JSON 字符串类型，拒绝非法 Unicode，不 trim。
- `entity/SysUser`、`mapper/SysUserMapper`：认证所需的只读用户/商家状态投影；使用唯一索引按规范用户名查询，参数化 SQL，不新增表字段或其他业务 Entity。
- `config/AuthConfig`：BCryptPasswordEncoder(12)、SecureRandom、UTC 毫秒时钟。
- `service/AuthService`、`LoginSessionService`：密码与状态校验、Redis 登录态及补偿；`vo` 只输出既有登录和用户字段。

登录顺序为：原始输入校验 → Locale.ROOT 小写 → 查询用户及关联商家 → BCrypt matches（不存在账号也验证占位哈希）→ 检查状态 → 创建 Redis 登录态 → 短事务更新 last_login_at 并确认登录态仍存在 → 提交成功 → 返回 Token。商家管理员要求 ACTIVE 商家，系统管理员允许 NULL 商家；所有凭据/停用拒绝均是 401 LOGIN_FAILED，提示一致、data=null。

### Token 与 Redis 数据结构

Token 使用 32 字节 SecureRandom 随机数，Base64 URL-safe 编码且无填充，含 256 位随机熵。SHA-256 仅用于 Token 摘要，密码始终使用 BCrypt。

- Key：`shop-pilot:auth:login:<SHA-256(Token 的 ASCII 文本)，64 位小写十六进制>`。
- Value：JSON，含 session_id、user_id、merchant_id（可 null）、role、issued_at（UTC Z 毫秒时间）。身份来自数据库；不含原始 Token、明文密码或密码哈希。
- session_id 是独立随机 UUID，用于精确判断本次创建记录的归属，不是认证凭据。
- 使用单条 SET NX + 两小时 TTL，防止覆盖其他设备记录；每次登录独立生成 Token。过期以 Redis TTL 为准，不另存可能偏移的过期时间。
- 返回的 expires_in 是确认时实际剩余整秒，通常为 7199～7200，不能把处理耗时追加为额外有效期。

原始 Token 仅在本次内存和成功 HTTP 响应中出现。请求、用户投影、临时登录态和登录响应的 toString 对密码、密码哈希及 Token 脱敏；日志不输出原始异常 message、凭据或 Redis 地址。

### 失败与补偿

MySQL 与 Redis 没有分布式原子事务。本批采用“创建但不交付 Token，失败撤销本次记录”的顺序：

| 失败点 | 处理 |
|---|---|
| 参数、密码或状态不合法 | 不创建登录态；参数 400，凭据拒绝 401 |
| Redis SET NX 异常或响应不确定 | 尝试条件删除本次记录，返回 503 AUTH_STATE_UNAVAILABLE，不更新登录时间 |
| SET NX 返回已存在 | 不覆盖、不删除已有登录态，返回 503 |
| last_login_at 更新失败或条件不再匹配 | 回滚本地事务，条件删除本次 Redis 记录，不返回 Token |
| Redis 最终确认失败、记录缺失或 TTL 非法 | 回滚登录时间，条件删除，返回 503 AUTH_STATE_UNAVAILABLE |
| MySQL 提交失败 | 在服务方法返回前捕获，并撤销本次记录；资源故障返回 503 DATA_SERVICE_UNAVAILABLE |
| 补偿时 Redis 仍不可用 | 只记录安全错误类型/追踪 ID，不返回 Token；可能残留的记录按原两小时 TTL 回收 |

本地更新使用 REQUIRES_NEW 的 TransactionTemplate，确保提交失败可被外层补偿捕获；不在事务内做 BCrypt 或首次 Redis 创建。事务内仅增加一次受 Redis 两秒超时约束的归属/TTL 确认，这是本批一致性与短时持锁之间的取舍，不承诺跨存储原子提交。

更新 SQL 再检查用户/商家状态、角色、商家及密码哈希是否仍与已校验记录一致；并发登录不将 last_login_at 回退。条件撤销使用 Redis Lua 比较完整 JSON 后删除，只处理本次 session_id 对应的记录，不做全用户删除，也不使用 Redis 锁或消息队列。[Spring Data Redis 脚本支持](https://docs.spring.io/spring-data/redis/reference/redis/scripting.html)

提交结果不确定时不能承诺 last_login_at 一定恢复旧值；禁止无条件回写旧时间覆盖其他设备的成功登录。补偿目标是撤销未交付令牌，异常时绝不返回一个被当作成功的 Token。网络在提交成功后断开仍可能留下用户未收到的令牌记录，该记录由 TTL 回收。

### 配置与当前测试结果

运行应用除 MySQL 变量外还必须提供 REDIS_HOST、REDIS_PORT、REDIS_PASSWORD、REDIS_DATABASE；REDIS_USERNAME 可选。不默认选择逻辑 DB，示例见 `.env.example`。数据库密码和 Redis 密码仅通过环境变量传入，不提交本地凭据；没有 JWT 密钥配置。

本轮使用 JDK 17.0.18、Maven 3.9.15：普通 `mvn test` 和无集成 Profile 的 `mvn verify` 均成功，最终 **131 项通过、失败/错误/跳过均为 0**，其中原有 52 项全部保留、新增 79 项。覆盖用户名、UTF-8 72/73 字节、BCrypt 成本/随机盐、系统管理员 NULL 商家、状态拒绝、TTL/多设备/摘要、Redis 创建/确认/补偿故障、数据库更新/提交失败及 JSON 脱敏。普通测试使用模拟 Redis、Mapper 和事务管理器，不依赖真实服务。

日志为 `target/login-core-unit.log`、`target/login-core-verify.log`、`target/login-core-dependencies.log`，报告为 `target/surefire-reports/`。这些结果不表示真实 MySQL 写入、Redis Lua/TTL 或生产登录已经验收通过。

### 真实认证集成测试：专用环境与当前结果

2026-11-06 开发者已批准测试目标：MySQL `192.168.82.100:3306/shop_pilot_auth_test`，专用账号 `shop_pilot_auth_test`；Redis `192.168.82.100:6379`、DB 15。测试配置固定这些非敏感目标，`AuthLoginIT` 的动态配置和写入前校验再次防止误用生产连接；密码只读取 `AUTH_TEST_DB_PASSWORD`、`AUTH_TEST_REDIS_PASSWORD`，可选 Redis ACL 用户名为 `AUTH_TEST_REDIS_USERNAME`。不使用 `DB_PASSWORD` 或生产配置回退，不执行 V001、DDL、FLUSHDB 或 FLUSHALL。

原只读 `integration` Profile 继续排除 Auth*IT；独立 `auth-integration` Profile 仅运行 Auth*IT，不能与 `integration` 同时启用。普通 `mvn test` 不运行任何 *IT，也不依赖真实 MySQL/Redis。`.env.auth-test.example` 仅为手动配置环境变量的模板，不会自动加载。

测试共设计 13 项：`AuthLoginIT` 10 项，覆盖登录返回、UTC 审计、多设备/TTL、错误密码/不存在/停用账号、停用商家、系统管理员空商家、Redis 写入响应丢失及确认失败、数据库事务失败和登录中途停用；`AuthRedisIT` 3 项，不启动 MySQL，独立验证真实登录态存储、TTL 与条件撤销。故障通过测试替身及当前测试事务内的 MySQL SIGNAL 注入，不停止共享服务或修改其配置；不能据此声称已验证物理断网、服务重启或提交结果不确定等场景。

执行命令（JDK 17，密码已设置为进程环境变量）：

```powershell
mvn verify -Pauth-integration
# MySQL 不可用时，仅运行真实 Redis 组件测试，不代表登录全链路通过。
mvn -Pauth-integration '-Dit.test=AuthRedisIT' test-compile failsafe:integration-test failsafe:verify
# 集成测试之后执行普通回归测试。
mvn test
```

当前实际结果：完整认证测试在首次 MySQL 建连时收到 `Access denied for user 'shop_pilot_auth_test'@'192.168.82.1'`，JUnit 记录 **1 个初始化错误**，10 个登录用例均未进入执行，未创建任何 MySQL 测试数据。不得将该结果报告为登录、SQL 映射或事务验收通过；需开发者修正专用账号的来源授权或密码后重跑。独立 Redis 测试 **3 项通过、失败/错误/跳过均为 0**，在 DB 15 真实执行摘要存储、两小时 TTL 与 Lua 条件撤销；本次随机命名空间无残留，总键数恢复。随后普通回归 **131 项通过、失败/错误/跳过均为 0**。

清理仅删除本次随机商家/用户 ID 与名称同时匹配的记录，Redis 仅扫描本次 UUID 前缀。每项测试后核对自身数据无残留，全套结束核对十张测试表行数和 DB 15 总键数恢复。Redis 故障时也通过 finally 尝试 SQL 清理；失败会使测试报错。正常测试不依赖测试线程事务自动回滚。已存在其他命名空间的键及业务库不会被清理。

认证 Filter、Bearer 身份消费、公开退出及当前用户接口仍未实现；内部补偿撤销通过不等于退出接口验收通过。日志为 `target/auth-live-verify.log`、`target/auth-live-redis.log`、`target/auth-live-regression.log`；报告为 `target/failsafe-reports/TEST-*.AuthLoginIT.xml`、`TEST-*.AuthRedisIT.xml` 和 `target/surefire-reports/`，应按报告类别查看，不混入旧的只读数据库测试结果。

### 本批文件清单

以下路径相对仓库根目录；新增文件目前尚未提交，最终以 Git Diff 为准。

| 状态 | 文件 |
|---|---|
| 修改 | `AGENTS.md` |
| 修改 | `README.md` |
| 修改 | `backend-java/.env.example` |
| 修改 | `backend-java/README.md` |
| 修改 | `backend-java/pom.xml` |
| 修改 | `backend-java/src/main/resources/application.properties` |
| 修改 | `backend-java/src/test/resources/application-unit.properties` |
| 新增 | `backend-java/.env.auth-test.example` |
| 新增 | `backend-java/src/main/java/com/shoppilot/backend/common/validation/UsernameNormalizer.java` |
| 新增 | `backend-java/src/main/java/com/shoppilot/backend/common/validation/Utf8ByteLength.java` |
| 新增 | `backend-java/src/main/java/com/shoppilot/backend/common/validation/Utf8ByteLengthValidator.java` |
| 新增 | `backend-java/src/main/java/com/shoppilot/backend/common/web/StrictStringDeserializer.java` |
| 新增 | `backend-java/src/main/java/com/shoppilot/backend/config/AuthConfig.java` |
| 新增 | `backend-java/src/main/java/com/shoppilot/backend/controller/AuthController.java` |
| 新增 | `backend-java/src/main/java/com/shoppilot/backend/dto/LoginRequest.java` |
| 新增 | `backend-java/src/main/java/com/shoppilot/backend/entity/SysUser.java` |
| 新增 | `backend-java/src/main/java/com/shoppilot/backend/mapper/SysUserMapper.java` |
| 新增 | `backend-java/src/main/java/com/shoppilot/backend/service/AuthService.java` |
| 新增 | `backend-java/src/main/java/com/shoppilot/backend/service/LoginSessionService.java` |
| 新增 | `backend-java/src/main/java/com/shoppilot/backend/vo/LoginResponse.java` |
| 新增 | `backend-java/src/main/java/com/shoppilot/backend/vo/UserView.java` |
| 新增 | `backend-java/src/test/java/com/shoppilot/backend/common/validation/CredentialValidationTests.java` |
| 新增 | `backend-java/src/test/java/com/shoppilot/backend/config/AuthConfigTests.java` |
| 新增 | `backend-java/src/test/java/com/shoppilot/backend/controller/AuthControllerTests.java` |
| 新增 | `backend-java/src/test/java/com/shoppilot/backend/persistence/AuthLoginIT.java` |
| 新增 | `backend-java/src/test/java/com/shoppilot/backend/service/AuthServiceTests.java` |
| 新增 | `backend-java/src/test/java/com/shoppilot/backend/service/LoginSessionServiceTests.java` |
| 新增 | `backend-java/src/test/resources/application-auth-integration.properties` |
| 新增 | `backend-java/src/test/resources/application-integration.properties` |
