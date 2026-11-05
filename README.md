# ShopPilot AI

面向外卖商家的智能运营助手，采用 Java + Python 双后端和 Vue 3 前端。
需求范围以 [需求文档](docs/REQUIREMENTS.md) 为准。

## 目录

- `backend-java/`：Spring Boot 业务后端。
- `agent-python/`：预留给 FastAPI + LangGraph 服务，尚未初始化。
- `frontend/`：预留给 Vue 3 前端，尚未初始化。
- `docs/`：需求、接口及开发文档。

## Java 开发环境

- JDK 17。
- Maven 3.6.3 或以上，本机已验证版本为 3.9.15。
- Spring Boot 4.1.2（开发者已确认），由 Maven 管理依赖，不需要单独安装。
- MyBatis：使用适配 Spring Boot 4.1 的 MyBatis Spring Boot Starter；建议 4.1.x，具体补丁版本待锁定。
- MySQL 8.x、Redis（沿用现有 Redis 7.x 基线，具体补丁版本待定）。

Spring Boot 4.1.2 的官方要求允许 JDK 17 和 Maven 3.6.3+，本项目继续使用 JDK 17。MyBatis Starter 3.0.x 面向 Boot 3.2～3.5，不能沿用为 Boot 4.1 的集成方案；官方已发布的 Starter 4.1.0 可作为候选，尚未在本项目锁定或运行验证。Spring Boot 4.x 的依赖管理、MVC/测试 Starter 和 JSON 兼容要求见[架构文档第 12.1 节](docs/ARCHITECTURE.md#121-java-依赖与-starter-兼容要求)。

当前正式基线为 JDK 17 + Spring Boot 4.1.2 + Maven + MyBatis + MySQL 8.x + Redis。backend-java 已有 MVC、Validation、Actuator 基础工程；当前尚未加入 MyBatis、MySQL 驱动和 Redis 客户端，不会连接业务数据库或 Redis。

## Java 公共基础设施

已实现 ApiResponse、字段校验错误对象、ErrorCode、BusinessException、全局异常处理、RequestIdFilter、ApiErrorWriter 和 Jackson 3 配置。代码位于 com.shoppilot.backend.common 与 config，使用现有 Maven 依赖，无 Lombok。

- 普通 JSON 返回 code/message/data/timestamp/requestId，data=null 保留；HTTP 状态按错误码设置。
- HTTP 405、406 和一般请求 Content-Type 415 使用开发者已确认的三个业务码；文件格式错误单独处理。
- /api/v1 与 /internal/v1 使用 X-Request-ID。外部 UUID Header 先校验，仍由 Java 生成主追踪 ID；内部 ID 仅供未来认证层校验授权后采用。Request ID 不参与身份认证。
- Actuator 保留原始响应；SSE 和文件不自动包装，响应已提交后不写入 JSON。
- 仅测试源码包含验证基础设施的 Controller，不向生产应用发布测试或业务接口。当前测试不连接 MySQL、Redis 或 Python。

API 协议和 Request ID 的完整规则见 [API.md](docs/API.md)。MyBatis 和业务接口仍等待后续授权接入。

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

在项目根目录的 PowerShell 中执行：

```powershell
cd backend-java
mvn clean verify
```

第一次构建需要联网下载依赖。

本次基础设施实施已使用 JDK 17.0.18、Maven 3.9.15 实际验证：首轮 `test` 为 37 项通过，补充边界样本后的最终 `verify` 为 **39 项通过，失败/错误/跳过均为 0**，并生成可执行 JAR。测试报告位于 `backend-java/target/surefire-reports/`，构建日志位于 `backend-java/target/infrastructure-verify.log`。

本机存在两处既有 Maven 缓存，默认单一缓存缺少部分插件文件。本次通过 Maven 3.9 的缓存链离线复用，未改 POM、未更改全局 Maven 配置、未下载新依赖。在已切换 JDK 17 且位于 backend-java 目录时，复现命令如下；其他电脑应按实际缓存路径调整：

```powershell
$buildCache = Join-Path (Get-Location) 'target\maven-cache'
$cacheTail = 'D:\maven_box\apache-maven-3.9.15\mvn_repo,' + (Join-Path $env:USERPROFILE '.m2\repository')
mvn -o "-Dmaven.repo.local=$buildCache" "-Dmaven.repo.local.tail=$cacheTail" verify
```

已覆盖响应五字段、null 保留、参数/返回值校验、未知 JSON 字段、405/406/两种 415、两个 503、Request ID 生成/校验/内部透传、Actuator、SSE 和文件响应边界。内部认证及真实 Python/SSE 断连联调属于后续阶段，本次测试不会将模拟上下文误称为真实授权验证。

## 启动

在 `backend-java/` 目录执行：

```powershell
mvn spring-boot:run
```

按 `Ctrl+C` 停止服务。

构建成功后，也可以在 `backend-java/` 目录运行打包产物：

```powershell
java -jar target/backend-java-0.0.1-SNAPSHOT.jar
```
