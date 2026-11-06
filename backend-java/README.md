# Java 持久层基础设施

本轮仅接入数据源与 MyBatis，不新增业务接口、Entity、认证或 Redis 集成，不修改已冻结的业务设计及 V001。现有主配置是 `src/main/resources/application.properties`，没有重复创建 application.yml。

## 依赖与包结构

- 保持 JDK 17、Spring Boot 4.1.2 和已有测试依赖。
- 锁定 `org.mybatis.spring.boot:mybatis-spring-boot-starter:4.1.0`，匹配 Boot 4.1；其传递依赖提供 JDBC Starter 和 HikariCP，不重复声明连接池或引入 MyBatis-Plus。[官方发布记录](https://github.com/mybatis/spring-boot-starter/releases/tag/mybatis-spring-boot-4.1.0)
- `com.mysql:mysql-connector-j` 为 runtime 依赖，版本由现有 Boot BOM 管理；当前受管版本为 Connector/J 9.7.0、HikariCP 7.0.2。驱动版本不等同于 MySQL 服务端版本，不因此升级服务端。
- Surefire/Failsafe 版本均沿用 Boot 管理的 3.5.6，Failsafe 仅在 Maven `integration` Profile 中启用。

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

打包启动中的“No MyBatis mapper was found”提示对应当前生产包尚无业务 Mapper；测试专用 Mapper 已验证扫描有效且不进入 JAR。后续添加首个业务 Mapper 后再随业务验证。服务端全局 UTC 仍是部署配置前提，本轮没有修改全局时区；Instant 基础转换现已补充，业务表实际写入及业务时间生成仍留待相应业务阶段验证。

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
