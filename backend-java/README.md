# Java 后端：持久层、认证与商家商品查询

本文按阶段保留数据源、UTC 映射及第一批登录核心的历史实现和验证记录。当前已实现 V01～V03 认证接口、Bearer 认证 Filter 及 V04～V06 商家商品查询；不开放注册，不使用 JWT 或完整 Spring Security Web 过滤链。主配置仍是 `src/main/resources/application.properties`。各阶段确认记录见对应章节；不改 V001、技术依赖、Python 或开发数据。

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
$env:DB_HOST = '192.168.82.100'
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
- `mvn verify -Pintegration`：先运行普通测试，再由 Failsafe 运行 `*IT`；集成测试明确激活 `integration` Spring Profile，使用主配置及真实环境变量，保留数据库健康检查。缺少环境或数据库不可达时应失败，不静默跳过。
- 集成测试通过 MyBatis 执行 `SELECT 1`、`SELECT DATABASE()`、`SELECT @@session.time_zone`、`SHOW TABLES`，断言数据库为 shop_pilot、会话为 +00:00、十张表名称正确；对固定表名白名单执行 `SELECT * ... LIMIT 0` 核对 122 列并确认 SELECT 权限，不读取业务行。
- 同时借用两条连接确认物理连接 ID 不同且都是 UTC；软驱逐后再次验证替换连接也是 UTC。测试只驱逐自身应用连接池，不修改数据库数据或全局配置。
- 集成测试启动真实随机端口 Web 服务，验证 `/actuator/health` 原生响应为 HTTP 200/UP。正常运行仍使用现有端口 8080，不新增业务或探针 Controller。

测试报告分别位于 `target/surefire-reports/`、`target/failsafe-reports/`。若本机单一 Maven 缓存缺少已有插件，可沿用根 README 中的缓存链方式，不修改全局 Maven 设置。

## 数据源接入验证记录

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
