# ShopPilot AI 生产一次性初始化工具（Bootstrap CLI）最终验收报告

- **日期**：2026-12-10
- **批次**：Batch 02（OCI Osaka ARM64 剩余验收解锁与全量回归）
- **最终验收结论**：`ENGINEERING=CLOSED`
- **生产状态**：`PRODUCTION_BOOTSTRAP=NOT_EXECUTED`、`PRODUCTION_ACCOUNT_CREATION=NOT_AUTHORIZED`

---

## A. Git 基线与变更核对

- **仓库路径**：`D:\Project\shop-pilot-ai`
- **分支**：`main...origin/main`
- **HEAD**：`66fdd9ed658a60e68d642421608c2483cdb233d6`
- **暂存区状态**：空（未执行 `git add`、`git commit`、`git push`、`git reset`、`git clean` 或 `git stash`）
- **已跟踪修改文件（7 个）**：
  1. `AGENTS.md`
  2. `backend-java/pom.xml`
  3. `backend-java/src/main/java/com/shoppilot/backend/mapper/MerchantMapper.java`
  4. `backend-java/src/main/java/com/shoppilot/backend/mapper/SysUserMapper.java`
  5. `deploy/README.md`
  6. `deploy/compose.yaml`
  7. `docs/DEPLOYMENT.md`
- **新增文件（16 个）**：
  - **主代码（10 个，位于 `backend-java/src/main/java/com/shoppilot/bootstrap/`）**：`BootstrapCliArgs.java`、`BootstrapErrorCode.java`、`BootstrapException.java`、`BootstrapLockManager.java`、`BootstrapPasswordReader.java`、`BootstrapRequest.java`、`BootstrapResult.java`、`MerchantBootstrapApplication.java`、`MerchantBootstrapService.java`、`MySqlBootstrapLockManager.java`
  - **测试（4 个，位于 `backend-java/src/test/java/com/shoppilot/bootstrap/`）**：`AuthBootstrapIT.java`、`BootstrapCliArgsAndPasswordReaderTests.java`、`MerchantBootstrapContextTests.java`、`MerchantBootstrapServiceTests.java`
  - **文档（2 个）**：`docs/PRODUCTION_BOOTSTRAP.md`、`docs/PRODUCTION_BOOTSTRAP_FINAL_REPORT.md`

未改动任何登录鉴权业务代码（`AuthService`、`AuthConfig`、`LoginAuthFilter` 等）或 `database/migrations/` 迁移文件，未修改生产 `deploy/.env`。

---

## B. 真实 MySQL 8.0.46 集成测试（`AuthBootstrapIT`）

| 项目 | 实测结果 |
| --- | --- |
| 执行状态 | **`PASS`（11 / 11 通过，0 失败 / 0 错误 / 0 跳过，总耗时 189.143s）** |
| MySQL 实际版本 | **`8.0.46`**（`@@global.time_zone = +00:00`，`@@session.time_zone = +00:00`） |
| 实际测试数据库 | **`shop_pilot_auth_test`**（已应用 V001～V004 共 15 张表；测试账号 `shop_pilot_auth_test` 仅授予 `SELECT, INSERT, UPDATE, DELETE ON shop_pilot_auth_test.*`） |
| 测试环境隔离证明 | 在 OCI Osaka 创建独立隔离容器 `shoppilot-auth-it-mysql`、独立数据卷 `shoppilot-auth-it-data`、独立桥接网络 `shoppilot-auth-it-network`、独立随机密码，端口仅绑定 `127.0.0.1:13306` 并经临时 SSH 隧道供本地 Maven 访问；未连接生产网络 `shoppilot_internal` 或生产库 `shop_pilot` |
| 测试前后数据状态 | 测试前 `merchant=0`、`sys_user=0`；测试后 `merchant=0`、`sys_user=0` |
| 清理状态 | 已删除 `shoppilot-auth-it-mysql`、`shoppilot-auth-it-data`、`shoppilot-auth-it-network`、`/tmp/shoppilot-auth-it-*` 及临时 SSH 端口转发进程 |
| Failsafe 测试报告路径 | `backend-java/target/failsafe-reports/TEST-com.shoppilot.bootstrap.AuthBootstrapIT.xml` |

### 11 项 `AuthBootstrapIT` 逐项实测明细

| # | 测试方法 | 结果 | 耗时（s） |
| --- | --- | --- | ---: |
| 1 | `bootstrapsMerchantAndAdminAtomicallyWithBcrypt12AndNormalizedUsernameAndRedactedLogs` | `PASS` | 16.833 |
| 2 | `refusesWhenMerchantAlreadyExists` | `PASS` | 14.260 |
| 3 | `concurrentBootstrapThreadsAllowExactlyOneWinner` | `PASS` | 21.934 |
| 4 | `rollsBackMerchantWhenUserInsertFailsUnexpectedly` | `PASS` | 11.585 |
| 5 | `rollsBackMerchantWhenDuplicateUsernameViolatesUniqueConstraint` | `PASS` | 11.350 |
| 6 | `refusesWhenUserAlreadyExistsEvenIfMerchantTableIsEmpty` | `PASS` | 11.342 |
| 7 | `rejectsConcurrentBootstrapWhenExternalConnectionHoldsNamedLock` | `PASS` | 18.123 |
| 8 | `minimalSpringContextExcludesWebRedisAndAgentRuntime` | `PASS` | 3.263 |
| 9 | `rollsBackTransactionWhenMerchantInsertFailsUnexpectedly` | `PASS` | 12.132 |
| 10 | `rollsBackTransactionWhenDuplicateMerchantCodeViolatesUniqueConstraint` | `PASS` | 10.702 |
| 11 | `refusesSecondBootstrapAfterSuccessfulInitialization` | `PASS` | 38.712 |

---

## C. ARM64 Docker 原生构建与隔离容器 CLI 冒烟验证

- **目标构建节点**：OCI Osaka（`dev-server-osaka`，Ubuntu 24.04.1 `aarch64`）
- **Docker / Compose 版本**：`Docker version 29.10.1`、`Docker Compose version v5.8.1`
- **源码快照核对**：本地打包 165 个干净源码文件（严格排除 `.git`、`.env`、`target`、`node_modules`、`.venv`、`backups`、私钥），传输至 `/tmp/shoppilot-bootstrap-verify`（不触碰 `/opt/shoppilot`），本地与远端 SHA-256 完全一致：`40f3eec2c1b7524fbbe833fb6f03eb4daf262faa4cb3ca1793ea33a941de00d7`
- **临时构建标签**：`shoppilot/backend-java:auth-bootstrap-batch02-test`（生产 `shoppilot/backend-java:v1` 前后镜像 ID 保持完全一致：`sha256:cdeb36dc893b4980160e05675ed9a538a0fc1cdabd931a43e15fc3429ebdfb47`）
- **构建结果**：**`PASS`**
  - 构建平台与镜像架构：`OS=linux`、`ARCH=arm64`（原生 `aarch64` 构建，无跨架构模拟）
  - 镜像 SHA-256：`sha256:97adcd9968b102e38f4b25712e10286a93ce0c4125589d71ef20a54e7b4bc3b8`
  - 镜像大小：`482615494` 字节（`483MB`）
  - 构建耗时：`57s`（Spring Boot `Layout: ZIP`，编译 160 个主源码文件，默认 `ENTRYPOINT` 保持原样）
- **隔离容器 CLI 冒烟测试（`--network none --memory=512m --cpus=0.5 --pids-limit=128 --security-opt=no-new-privileges:true`）**：**`PASS`**
  - `--help`：退出码 `0`，正常输出用法，未启动 Tomcat/Web/Redis/DB（`ARM64_HELP_WEB_STARTED=FALSE`）
  - `--password=FakeSecret999!`：退出码 `2`，`INVALID_ARGUMENT`，`LEAKED=FALSE`
  - `-p=FakeSecret999!`：退出码 `2`，`INVALID_ARGUMENT`，`LEAKED=FALSE`
  - `--admin-password=FakeSecret999!`：退出码 `2`，`INVALID_ARGUMENT`，`LEAKED=FALSE`
  - `--password-hash=$2a$12$FakeHash999`：退出码 `2`，`INVALID_ARGUMENT`，`LEAKED=FALSE`
  - `--password-stdin` 传入过短密码：退出码 `2`，`VALIDATION_FAILED`（连库前即拦截）
- **临时资源清理**：已删除临时镜像 `shoppilot/backend-java:auth-bootstrap-batch02-test` 及 `/tmp/shoppilot-bootstrap-verify` 目录

---

## D. 安全审查

- **密码安全**：`PASS` — 复用 `AuthConfig` 的 `BCryptPasswordEncoder(12)`；最小 12 字符、最大 72 UTF-8 字节（不截断、不 trim、不小写）；CLI 拒绝 `--password`/`-p`/`--admin-password`/`--password-hash`；交互输入使用 `Console.readPassword()` 并在 `finally` 清零 `char[]`；流读取缓冲 `chunk`/`bytes` 在 `finally` 清零；日志/异常/stdout/`toString()` 零明文与零哈希泄漏。
- **并发锁**：`PASS` — `MySqlBootstrapLockManager` 使用单条专用 JDBC `Connection` 核验 UTC `+00:00` 并执行 `GET_LOCK`/`RELEASE_LOCK`，外层 `try-with-resources` 包裹完整 `TransactionTemplate`（覆盖 `COMMIT`/`ROLLBACK`）；校验失败必关闭连接，`RELEASE_LOCK` 异常或返回非 `1` 时主动调用 `HikariDataSource.evictConnection(connection)` 驱逐物理连接；真实 MySQL 8.0.46 并发锁与双线程竞态已实测通过。
- **事务原子性**：`PASS` — `PROPAGATION_REQUIRES_NEW`、`ISOLATION_REPEATABLE_READ`；双表判空；商家或用户任一写入失败均整体回滚（已在真实 MySQL 8.0.46 验证故障注入回滚及 `uk_merchant_code` / `uk_user_username` 唯一约束冲突回滚）。
- **Spring 上下文隔离**：`PASS` — `com.shoppilot.bootstrap` 与 `com.shoppilot.backend` 双向零扫描隔离；`WebApplicationType.NONE`；单元与集成测试均验证上下文不含 `authController`、`loginAuthFilter`、`internalServiceAuthFilter`、`agentExecutionRuntime`、`executionRecoveryLifecycle`、`stringRedisTemplate` 且无 Web 端口。
- **生产环境隔离**：`PASS` — 验收前后 OCI Osaka 全部 6 个生产容器 ID、`StartedAt`、`healthy` 状态、`shoppilot/backend-java:v1` SHA-256 及 `/opt/shoppilot` Git 状态 100% 一致，零生产写入与零容器重启。

---

## E. Compose 与自动化 YAML 审计

- **上一轮退出码 1 根因说明**：上一轮在本地 Windows 执行单行 Python YAML 检查时，本地 Python 未安装 `PyYAML` 第三方库（报错 `ModuleNotFoundError: No module named 'yaml'`），并非 `deploy/compose.yaml` 本身存在语法或安全问题。
- **本轮在 OCI Osaka（Docker Compose v5.8.1 + Python 3.12.3 + PyYAML 6.0.1，使用独立项目名 `shoppilot-compose-audit-tmp` 及虚构 `dummy.env`）自动化审计结果**：**`PASS`**
  - `docker compose -f deploy/compose.yaml --env-file dummy.env config --quiet`：退出码 `0`
  - `docker compose -f deploy/compose.yaml --env-file dummy.env --profile tools config --quiet`：退出码 `0`
  - 默认服务列表（`config --services`）：`agent-python backend-java frontend knowledge-init mysql mysql-schema-check qdrant redis`（**不含 `merchant-bootstrap`**，`DEFAULT_UP_EXCLUDES_BOOTSTRAP=TRUE`）
  - `tools` profile 服务列表：`agent-python backend-java frontend knowledge-init merchant-bootstrap mysql mysql-migrate mysql-schema-check qdrant redis`（**包含 `merchant-bootstrap`**，`TOOLS_PROFILE_INCLUDES_BOOTSTRAP=TRUE`）
  - PyYAML 6.0.1 自动化结构与安全断言脚本（`PYYAML_AUDIT=PASS`）：验证 `profiles==['tools']`、`restart=='no'`、无 `ports`、`networks==['internal']`（无 `web`）、`entrypoint` 含 `-Dloader.main=com.shoppilot.bootstrap.MerchantBootstrapApplication` 与 `/app/app.jar`、`environment` 仅含 `DB_HOST,DB_NAME,DB_PASSWORD,DB_PORT,DB_USERNAME,TZ` 且 `DB_PASSWORD` 引用 `${MYSQL_APP_PASSWORD...}`（无硬编码密码）、`security_opt` 含 `no-new-privileges:true`。

---

## F. 最终全量回归汇总

| 测试套件 / 验收项 | 状态 | 执行 / 通过 | 失败 / 错误 / 跳过 |
| --- | --- | ---: | --- |
| `BootstrapCliArgsAndPasswordReaderTests` | `PASS` | 13 / 13 | 0 / 0 / 0 |
| `MerchantBootstrapServiceTests` | `PASS` | 8 / 8 | 0 / 0 / 0 |
| `MerchantBootstrapContextTests` | `PASS` | 1 / 1 | 0 / 0 / 0 |
| `backend-java` 全量单元测试（含上述 22 项） | `PASS` | 2422 / 2422 | 0 / 0 / 0 |
| Maven `package`（JDK 17.0.18，Spring Boot 4.1.2 `Layout: ZIP`） | `PASS` | 1 / 1 | `BUILD SUCCESS` |
| 本地成品 JAR CLI 冒烟（`--help` + 4 类禁用密码参数） | `PASS` | 5 / 5 | 0 失败 / 0 泄漏 |
| `AuthBootstrapIT`（真实 MySQL 8.0.46，`shop_pilot_auth_test`） | `PASS` | 11 / 11 | 0 / 0 / 0 |
| OCI Osaka 原生 ARM64 Docker 构建（`linux/arm64`，`483MB`） | `PASS` | 1 / 1 | 0 失败 |
| ARM64 容器 CLI 冒烟（`--network none`，`--help` + 4 类禁用密码 + 短密码） | `PASS` | 6 / 6 | 0 失败 / 0 泄漏 |
| Docker Compose v5.8.1 + PyYAML 6.0.1 自动化审计 | `PASS` | 1 / 1 | 0 失败 |

---

## G. 生产环境前后状态对比（OCI Osaka）

| 生产容器 | Phase 0 启动前 Container ID（前 12 位） & StartedAt | Phase 4 验收后状态 | 是否变更 |
| --- | --- | --- | --- |
| `shoppilot-mysql-1` | `c2c081605016` / `2026-12-10T05:20:54.582084241Z` | 完全一致 / `healthy` | 否 |
| `shoppilot-redis-1` | `e6be3eabd8c2` / `2026-12-10T05:20:54.459140813Z` | 完全一致 / `healthy` | 否 |
| `shoppilot-qdrant-1` | `974e52b18b74` / `2026-12-10T05:58:02.871806507Z` | 完全一致 / `healthy` | 否 |
| `shoppilot-agent-python-1` | `8234d34d83f4` / `2026-12-10T05:58:02.754189376Z` | 完全一致 / `healthy` | 否 |
| `shoppilot-backend-java-1` | `dadcc2a49888` / `2026-12-10T06:00:32.718220453Z` | 完全一致 / `healthy` | 否 |
| `shoppilot-frontend-1` | `9e03f924a43e` / `2026-12-10T06:03:12.776088287Z` | 完全一致 / `healthy` | 否 |

生产镜像 `shoppilot/backend-java:v1` 前后均为 `sha256:cdeb36dc893b4980160e05675ed9a538a0fc1cdabd931a43e15fc3429ebdfb47`；`/opt/shoppilot` 前后均干净停留在 `main@66fdd9ed658a60e68d642421608c2483cdb233d6`；临时容器、卷、网络、镜像及 `/tmp` 目录均已核验零残留。

---

## H. 最终验收结论

- **`ENGINEERING=CLOSED`**
- **`PRODUCTION_BOOTSTRAP=NOT_EXECUTED`**
- **`PRODUCTION_ACCOUNT_CREATION=NOT_AUTHORIZED`**
