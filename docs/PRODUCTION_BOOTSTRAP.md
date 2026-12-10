# ShopPilot AI 生产环境一次性初始商家与管理员初始化操作说明

本工具用于**全新生产数据库（V001～V004 已迁移完成且 `merchant` 与 `sys_user` 表均为空）**的一次性初始商家与主管理员账号创建。

## 1. 安全边界与设计保证

- **不开放公开注册 API**，不修改现有登录鉴权与会话逻辑。
- **独立最小非 Web 上下文**：入口为 `com.shoppilot.bootstrap.MerchantBootstrapApplication`（位于 `com.shoppilot.bootstrap`，与主应用 `com.shoppilot.backend` 双向零扫描隔离），强制 `WebApplicationType.NONE`，不启动 Tomcat/HTTP 服务，不加载 Redis、Agent Runtime 或 Execution Recovery，不影响正在运行的 `backend-java` 容器。
- **密码合规**：复用项目冻结的 `BCryptPasswordEncoder(12)`（自动随机盐，仅存完整哈希），原始密码至少 12 字符、最多 72 个 UTF-8 字节（禁止截断、trim 或大小写转换）；禁止通过命令行参数传入密码；日志、异常和标准输出均不打印明文密码或密码哈希。
- **用户名规范**：复用 `UsernameNormalizer`（4～32 位 ASCII 字母数字及非连续 `. _ -`，校验通过后以 `Locale.ROOT` 统一小写入库）。
- **连接级互斥锁 + 原子事务**：使用一条**专用 JDBC Connection** 执行 `SELECT GET_LOCK('shoppilot:bootstrap:<db>', 0)`，在持有该连接期间通过 `TransactionTemplate`（`REQUIRES_NEW`、`REPEATABLE_READ`）检查两张表均为空并原子写入 `ACTIVE` 商家与 `ACTIVE` `MERCHANT_ADMIN`；**仅在事务真正提交或回滚之后**才在同一条专用连接上执行 `RELEASE_LOCK` 并关闭连接；仅在事务提交成功后才报告初始化成功。

## 2. 如何安全提供初始化参数

非敏感参数通过 CLI 选项传入：

- `--merchant-code <CODE>`：2～32 位 ASCII（字母数字及非连续 `. _ -`，区分大小写，全局唯一）。
- `--merchant-name <NAME>`：1～100 字符，禁止首尾空白和控制字符。
- `--username <USERNAME>`：4～32 位 ASCII（满足 `UsernameNormalizer.PATTERN`，入库前统一转为小写）。
- `--display-name <DISPLAY_NAME>`：1～64 字符，禁止首尾空白和控制字符。

管理员初始密码**严禁**通过 `--password`、`-p`、`--admin-password` 或 `--password-hash` 传入（工具会直接以退出码 `2` 拒绝且不回显参数值）。仅允许以下三种安全方式之一：

1. **交互式终端输入（推荐）**：不传密码选项，配合 `docker compose run --rm -it` 在终端无回显输入两次确认。
2. **受保护密码文件（`--password-file <PATH>`）**：以 `chmod 600` 写入临时文件并只读挂载进一次性容器，执行完成后立即删除宿主机临时文件；工具仅剥离末尾至多一个 `\r\n` 或 `\n`，不 trim 空格。
3. **标准输入（`--password-stdin`）**：通过管道配合 `docker compose run --rm -T` 传入，避免密码进入进程列表（`ps`）或命令历史。

## 3. 执行步骤（OCI 生产环境）

前置条件：

1. 已完成数据库迁移 V001～V004，`mysql-schema-check` 通过。
2. 已构建包含初始化工具的新版 `shoppilot/backend-java` 镜像（不会停止或重启正在运行的 `backend-java` 容器）。
3. 确认目标库 `merchant` 与 `sys_user` 表均为空。

### 方式 A：交互式终端执行（推荐）

```bash
docker compose -f deploy/compose.yaml --profile tools run --rm -it --no-deps \
  merchant-bootstrap \
  --merchant-code PROD_M001 \
  --merchant-name "示例正式商家" \
  --username shop_admin \
  --display-name "店铺主管理员"
```

终端将提示无回显输入初始密码并二次确认。

### 方式 B：通过受保护密码文件执行

```bash
# 1. 创建仅当前用户可读的临时密码文件（不要写入仓库或 deploy/.env）
umask 077
printf '%s' 'REPLACE_WITH_STRONG_PASSWORD' > /tmp/shoppilot-bootstrap.pw

# 2. 只读挂载运行一次性初始化容器（--no-deps 避免触发其他服务变更）
docker compose -f deploy/compose.yaml --profile tools run --rm --no-deps \
  -v /tmp/shoppilot-bootstrap.pw:/run/secrets/bootstrap_pw:ro \
  merchant-bootstrap \
  --merchant-code PROD_M001 \
  --merchant-name "示例正式商家" \
  --username shop_admin \
  --display-name "店铺主管理员" \
  --password-file /run/secrets/bootstrap_pw

# 3. 无论成功或失败，立即清除临时密码文件
shred -u /tmp/shoppilot-bootstrap.pw 2>/dev/null || rm -f /tmp/shoppilot-bootstrap.pw
```

### 方式 C：通过标准输入管道执行

```bash
# 注意使用 -T 关闭伪终端，避免回显或 TTY 干扰
docker compose -f deploy/compose.yaml --profile tools run --rm -T --no-deps \
  merchant-bootstrap \
  --merchant-code PROD_M001 \
  --merchant-name "示例正式商家" \
  --username shop_admin \
  --display-name "店铺主管理员" \
  --password-stdin < /tmp/shoppilot-bootstrap.pw
```

## 4. 如何确认初始化成功

1. 命令退出码为 `0`，标准输出打印 `初始化成功（事务已提交）：` 及 `merchant_id`、`merchant_code`、`merchant_status=ACTIVE`、`user_id`、`username`（小写规范值）、`role=MERCHANT_ADMIN`、`user_status=ACTIVE`（不含密码及哈希）。
2. 可通过只读查询确认两张表各有 1 条记录且关联正确（不查询或打印 `password_hash`）：

```bash
docker compose -f deploy/compose.yaml exec -T mysql \
  sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot "$MYSQL_DATABASE" -e "SELECT id, merchant_code, name, status FROM merchant; SELECT id, merchant_id, username, display_name, role, status FROM sys_user;"'
```

3. 使用前端登录页或 `POST /api/v1/auth/login` 验证账号密码可正常登录（复用现有登录链路）。

## 5. 如何处理失败

| 退出码 / 错误码 | 含义 | 处理方式 |
| --- | --- | --- |
| `2` / `INVALID_ARGUMENT` | 命令行参数错误、使用了禁止的 `--password` 选项、密码文件不可读或两次输入不一致 | 尚未连接数据库；修正命令参数后重试 |
| `2` / `VALIDATION_FAILED` | 参数长度、格式、空白、UTF-8 编码或 72 字节密码上限校验失败 | 尚未连接数据库；按规则调整输入后重试 |
| `1` / `CONCURRENT_BOOTSTRAP_IN_PROGRESS` | 另一进程正在持有 MySQL 初始化命名锁 | 等待正在执行的初始化完成并核对结果，切勿强行并发重试 |
| `1` / `MERCHANT_ALREADY_EXISTS` 或 `USER_ALREADY_EXISTS` | `merchant` 或 `sys_user` 表非空（已初始化或存在部分数据） | **立即停止**，只读核查两张表当前数据；禁止强行覆盖 |
| `1` / `DUPLICATE_MERCHANT_CODE` / `DUPLICATE_USERNAME` / `PERSISTENCE_FAILED` | 写入或提交异常 | 事务已自动回滚且命名锁已释放，不会留下半初始化状态；检查 MySQL 状态与日志后决定是否重跑 |
| `1` / `LOCK_ERROR` | 数据库不可达、会话时区非 `+00:00` 或获取锁失败 | 检查 MySQL 健康状态与 UTC 时区配置后再执行 |

## 6. 如何保证不重复初始化

1. **强制双表判空**：在事务内同时检查 `merchant` 与 `sys_user` 行数，只要任一表非空（包括仅有商家或仅有系统管理员的半初始化状态）即拒绝执行并回滚。
2. **连接级 MySQL 命名锁**：通过同一条专用 JDBC Connection 持有 `GET_LOCK` 直至事务 `COMMIT`/`ROLLBACK` 完成，防止并发执行绕过判空。
3. **数据库唯一约束兜底**：`merchant.uk_merchant_code` 与 `sys_user.uk_user_username`（`ascii_general_ci`）在存储层提供最终唯一性保护。
4. **一次性容器**：`merchant-bootstrap` 属于 `tools` profile 且 `restart: "no"`，不会随 `docker compose up -d` 自动运行。

## 7. 隔离 MySQL 集成测试与当前工程验收状态

当前验收结论以 [生产初始化工具最终验收报告](PRODUCTION_BOOTSTRAP_FINAL_REPORT.md) 为准（**`ENGINEERING=CLOSED`**、**`PRODUCTION_BOOTSTRAP=NOT_EXECUTED`**、**`PRODUCTION_ACCOUNT_CREATION=NOT_AUTHORIZED`**）：

| 验证项 | 状态 | 说明 |
| --- | --- | --- |
| Bootstrap 单元测试 + 最小上下文隔离测试 | `PASS` | 22/22（含锁连接释放、Hikari 异常驱逐、72 字节密码上限、日志零明文/零哈希校验） |
| `backend-java` 全量单元测试 + ZIP Layout JAR 打包 | `PASS` | 2422/2422（JDK 17.0.18，0 失败/0 错误/0 跳过） |
| 独立 JAR CLI 冒烟测试（`--help` 与 4 类禁用密码参数） | `PASS` | `--help` 退出码 `0`；`--password`/`-p`/`--admin-password`/`--password-hash` 均退出码 `2` 且零泄漏 |
| `AuthBootstrapIT`（11 项真实 MySQL 8.0.46 集成测试） | `PASS` | 11/11（OCI Osaka 隔离 `mysql:8.0.46` 容器，`shop_pilot_auth_test`，UTC `+00:00`，V001～V004，测试前后 0 行，已清理隔离资源） |
| Docker Compose v5.8.1 + PyYAML 6.0.1 审计与 `linux/arm64` 镜像/容器验证 | `PASS` | 原生 `linux/arm64` 构建 `483MB`（57s），`--network none` 容器冒烟 6/6 通过，`config --quiet` 与 PyYAML 安全断言全通过，已清理临时镜像 |

在专用隔离测试库（MySQL 8.0，库名强制锁死 `shop_pilot_auth_test`，可通过 `AUTH_TEST_DB_HOST`/`AUTH_TEST_DB_PORT`/`AUTH_TEST_DB_USERNAME` 覆盖连接地址，密码通过 `AUTH_TEST_DB_PASSWORD` 注入）可达时执行：

```powershell
cd backend-java
.\mvnw.cmd -B -ntp -Pauth-integration "-DargLine=-Djdk.httpclient.disableRetryConnect=true -Djdk.httpclient.enableAllMethodRetry=false" "-Dtest=BootstrapCliArgsAndPasswordReaderTests,MerchantBootstrapServiceTests,MerchantBootstrapContextTests" "-Dit.test=AuthBootstrapIT" verify
```

在具备 Docker Engine 与 Docker Compose 的 ARM64 构建环境（隔离临时目录，不重建/不重启现有生产容器）执行：

```bash
docker compose -f deploy/compose.yaml --profile tools config --quiet
docker buildx build --platform linux/arm64 -t shoppilot/backend-java:bootstrap-verify -f backend-java/Dockerfile backend-java --load
docker run --rm --entrypoint java shoppilot/backend-java:bootstrap-verify \
  -Dloader.main=com.shoppilot.bootstrap.MerchantBootstrapApplication -jar /app/app.jar --help
```
