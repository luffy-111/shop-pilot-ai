# ShopPilot AI 生产环境一次性双管理员初始化操作说明

本工具用于**全新生产数据库（V001～V004 已迁移完成且 `merchant` 与 `sys_user` 表均为空）**的一次性原子初始化，在同一个数据库事务中创建全部三个实体：

1. **首个正式商户（`Merchant`）**：`status = ACTIVE`。
2. **商户管理员（`MERCHANT_ADMIN`）**：绑定新创建商户的 `merchant_id`，`status = ACTIVE`。
3. **平台超级管理员（`SYSTEM_ADMIN`）**：`merchant_id = NULL`，`status = ACTIVE`。

## 1. 安全边界、原子事务与角色权限差异

- **不开放公开注册 API**，不放宽后端业务接口权限。
- **独立最小非 Web 上下文**：入口为 `com.shoppilot.bootstrap.MerchantBootstrapApplication`（位于 `com.shoppilot.bootstrap`，与主应用 `com.shoppilot.backend` 双向零扫描隔离），强制 `WebApplicationType.NONE`，不启动 Tomcat/HTTP、Redis、Agent Runtime 或 Execution Recovery，不影响正在运行的 `backend-java` 容器。
- **双账号独立密码与合规加密**：两个账号必须使用不同的规范化用户名与不同的初始密码；复用 `BCryptPasswordEncoder(12)`（各自自动随机盐，仅存完整哈希）；原始密码至少 12 字符、最多 72 个 UTF-8 字节（禁止截断、trim、大小写转换）；禁止通过命令行参数传入密码；日志、异常与标准输出零明文、零哈希。
- **专用连接级 MySQL 命名锁 + 原子事务**：
  1. 独占一条专用 JDBC `Connection` 校验 `@@session.time_zone = '+00:00'` 并获取 `SELECT GET_LOCK('shoppilot:bootstrap:<db>', 0)`。
  2. 在持有该连接期间开启 `REQUIRES_NEW` / `REPEATABLE_READ` 事务，依次检查 `merchant` 与 `sys_user` 均为空 → 插入 `Merchant` → 获取自增 ID → 插入 `MERCHANT_ADMIN`（绑定 `merchant_id`）→ 插入 `SYSTEM_ADMIN`（`merchant_id = NULL`）→ 事务内回查核验全部三条记录。
  3. 任一步骤失败、唯一约束冲突或校验异常均整体回滚，不留半初始化状态。
  4. **仅在事务真正 `COMMIT` 或 `ROLLBACK` 之后**才在同一条专用连接上执行 `RELEASE_LOCK`（异常时主动驱逐 Hikari 物理连接）并关闭连接。
- **两种角色登录与权限隔离**：
  - `MERCHANT_ADMIN`：登录后经 `GET /api/v1/users/me` 与 `GET /api/v1/merchants/me` 双重核验，进入商户工作台（`/overview`），禁止访问平台管理员专属路由 `/admin`。
  - `SYSTEM_ADMIN`：登录后仅核验 `GET /api/v1/users/me`（`role = SYSTEM_ADMIN` 且 `merchant_id = NULL`），进入独立平台管理入口（`/admin`）；前端不调用 `/api/v1/merchants/me`，后端 `LoginAuthFilter` 继续对 `/api/v1/merchants/me` 及全部商户业务接口返回 `403 MERCHANT_SCOPE_REQUIRED`，绝不绕过商户数据隔离。

## 2. 如何安全提供初始化参数

非敏感参数通过 CLI 选项传入（共 6 个必填参数）：

- `--merchant-code <CODE>`：2～32 位 ASCII（字母数字及非连续 `. _ -`，区分大小写，全局唯一）。
- `--merchant-name <NAME>`：1～100 字符，禁止首尾空白与控制字符。
- `--username <MERCHANT_ADMIN_USERNAME>`：4～32 位 ASCII（`UsernameNormalizer` 规范化为小写）。
- `--display-name <MERCHANT_ADMIN_DISPLAY_NAME>`：1～64 字符，禁止首尾空白与控制字符。
- `--system-admin-username <SYSTEM_ADMIN_USERNAME>`：4～32 位 ASCII（规范化为小写，且不能与商户管理员用户名相同）。
- `--system-admin-display-name <SYSTEM_ADMIN_DISPLAY_NAME>`：1～64 字符，禁止首尾空白与控制字符。

**严禁**通过 `--password`、`-p`（含 `-p=<值>` 与 `-p<值>` 连写形式）、`--admin-password`、`--merchant-admin-password`、`--system-admin-password`、`--password-hash` 或位置参数传递密码（工具直接以退出码 `2` 拒绝且不回显任何原始参数值）。仅允许以下两种安全方式之一：

1. **交互式终端输入（生产推荐）**：省略密码文件参数，配合 FinalShell 与 `docker compose ... run --rm -it --no-deps`，通过 `Console.readPassword()` 无回显依次输入并二次确认「商户管理员密码」与「平台超级管理员密码」，使用后立即在 `finally` 清零 `char[]`。
2. **成对受保护密码文件**：同时指定 `--password-file <PATH1>` 与 `--system-admin-password-file <PATH2>`（两个不同的 `0600` 只读文件，用完立即 `shred -u` / `rm -f`）。

## 3. 生产执行步骤（待负责人单独授权后于 FinalShell 执行）

```bash
cd /opt/shoppilot
SHOPPILOT_IMAGE_TAG=<RELEASE_TAG> \
  docker compose -f deploy/compose.yaml --env-file deploy/.env --profile tools \
  run --rm -it --no-deps merchant-bootstrap \
  --merchant-code qiang-shop \
  --merchant-name "强A的店铺" \
  --username qiang \
  --display-name "强A" \
  --system-admin-username shop-root \
  --system-admin-display-name "Shop管理员"
```

终端将依次提示无回显输入并确认 `MERCHANT_ADMIN` 与 `SYSTEM_ADMIN` 各自独立的初始密码。

## 4. 如何确认初始化成功

1. 命令退出码为 `0`，标准输出打印 `[Merchant]`、`[MERCHANT_ADMIN]`、`[SYSTEM_ADMIN]` 三组脱敏摘要（不含任何密码或哈希）。
2. 执行只读核验 SQL（禁止查询 `password_hash`）：

```bash
docker exec shoppilot-mysql-1 sh -c \
  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot shop_pilot -e "SELECT id, merchant_code, name, status FROM merchant; SELECT id, merchant_id, username, display_name, role, status FROM sys_user ORDER BY id;"'
```

预期：`merchant` 恰好 1 行（`qiang-shop` / `ACTIVE`）；`sys_user` 恰好 2 行（`qiang` / `MERCHANT_ADMIN` / 绑定该 `merchant_id`、`shop-root` / `SYSTEM_ADMIN` / `merchant_id = NULL`）。

## 5. 双管理员版本生产发布与镜像标签兼容策略（待单独授权，尚未执行）

> [!IMPORTANT]
> 本节仅记录**未来获得负责人正式授权后的发布与回滚步骤**，当前尚未在生产环境执行，也未修改生产 `deploy/.env` 或 `deploy/compose.yaml`。

本次双管理员升级同时涉及 **`backend-java`**（双管理员原子初始化）与 **`frontend`**（`SYSTEM_ADMIN` 登录核验与 `/admin` 隔离入口），**`agent-python` 本次无代码变更**。由于 `deploy/compose.yaml` 中 `backend-java`、`agent-python`、`frontend` 与 `merchant-bootstrap` 四个服务当前共用同一个环境变量 `${SHOPPILOT_IMAGE_TAG:-v1}`，未来正式发布时必须按以下顺序操作，严禁仅修改为 Java 单体标签：

1. **保留原镜像回滚标签**（禁止覆盖现有 `v1` 镜像）：
   ```bash
   docker tag shoppilot/backend-java:v1 shoppilot/backend-java:rollback-v1
   docker tag shoppilot/frontend:v1 shoppilot/frontend:rollback-v1
   docker tag shoppilot/agent-python:v1 shoppilot/agent-python:rollback-v1
   ```
2. **在 OCI Osaka（原生 ARM64）构建新版本 Java 与 Frontend 镜像**（以 `<RELEASE_TAG>` 占位，例如 `v1.1-dual-admin`）：
   ```bash
   cd /opt/shoppilot
   docker build --platform linux/arm64 -t shoppilot/backend-java:<RELEASE_TAG> -f backend-java/Dockerfile backend-java
   docker build --platform linux/arm64 -t shoppilot/frontend:<RELEASE_TAG> -f frontend/Dockerfile .
   ```
3. **为未变更的 `agent-python:v1` 创建一致的新版本别名标签**（不重新构建、不重启 Python）：
   ```bash
   docker tag shoppilot/agent-python:v1 shoppilot/agent-python:<RELEASE_TAG>
   ```
4. **修改统一发布标签前核验三端镜像均已存在且架构为 `linux/arm64`**：
   ```bash
   for svc in backend-java frontend agent-python; do
     docker image inspect "shoppilot/${svc}:<RELEASE_TAG>" --format '{{.RepoTags}} {{.Os}}/{{.Architecture}} {{.Id}}'
   done
   ```
5. **切换 `deploy/.env` 中的 `SHOPPILOT_IMAGE_TAG=<RELEASE_TAG>`，并仅以 `--no-deps` 重建 `backend-java` 与 `frontend`**（不重建、不重启 `mysql`、`redis`、`qdrant`、`agent-python`）：
   ```bash
   docker compose -f deploy/compose.yaml --env-file deploy/.env up -d --no-deps backend-java frontend
   ```
6. **分别核验 `backend-java` 与 `frontend` 健康状态**（同时确认其余 4 个容器未重启）：
   ```bash
   docker compose -f deploy/compose.yaml --env-file deploy/.env ps
   docker compose -f deploy/compose.yaml --env-file deploy/.env exec -T backend-java curl -fsS http://127.0.0.1:8080/actuator/health
   docker compose -f deploy/compose.yaml --env-file deploy/.env exec -T frontend wget -qO- http://127.0.0.1/healthz
   ```

## 6. 失败处理与回滚边界

- **参数/校验失败（退出码 `2`）**：未连接数据库，修正参数后重试。
- **并发锁冲突 / 表非空 / 唯一约束冲突 / 写入失败（退出码 `1`）**：事务已自动整体回滚且命名锁已释放，不会留下仅含部分账号的状态；请先只读检查两张表状态后再决定处理方式。
- **应用镜像回滚流程（待需要时执行）**：
  1. 确认 `shoppilot/backend-java:v1`、`shoppilot/frontend:v1`、`shoppilot/agent-python:v1`（或 `rollback-v1`）均完整存在。
  2. 将 `deploy/.env` 中的 `SHOPPILOT_IMAGE_TAG` 改回 `v1`（或 `rollback-v1`）。
  3. 仅以 `--no-deps` 回退重建 `backend-java` 与 `frontend`，不触碰 `mysql`、`redis`、`qdrant`、`agent-python` 与任何数据卷：
     ```bash
     docker compose -f deploy/compose.yaml --env-file deploy/.env up -d --no-deps backend-java frontend
     ```
  4. 重新核验 `backend-java`（`/actuator/health`）与 `frontend`（`/healthz`）健康状态。
- **应用版本回退 ≠ 数据库数据回滚**：一旦初始化事务提交，镜像回退至原 `v1` 不会撤销已创建的商户与管理员记录；如需撤销数据库记录，必须单独按受控 MySQL 备份恢复流程操作。

## 7. 当前工程验收状态

完整实测证据见 [生产初始化工具最终验收报告](PRODUCTION_BOOTSTRAP_FINAL_REPORT.md)（**`ENGINEERING=CLOSED`**、**`PRODUCTION_BOOTSTRAP=NOT_EXECUTED`**、**`PRODUCTION_ACCOUNT_CREATION=NOT_AUTHORIZED`**）：

| 验证项 | 状态 | 实测摘要 |
| --- | --- | --- |
| Bootstrap 单元测试 + 最小上下文隔离 | `PASS` | 25/25（双账号初始化、独立密码、回滚、命名锁、无 TTY 安全失败、日志零泄漏） |
| `backend-java` 全量单元测试 + ZIP Layout JAR 打包 | `PASS` | 2425/2425（JDK 17.0.18，0 失败/0 错误/0 跳过） |
| 真实 MySQL 8.0.46 + 隔离 Redis 集成测试 | `PASS` | 13/13（`AuthBootstrapIT` 12/12 + `AuthDualRoleLoginIT` 1/1，测试前后 0 行） |
| 前端单元测试 + 生产构建 + Playwright 双角色 E2E | `PASS` | 单元 9/9 + `npm run build` + Playwright 10/10（`qiang` / `shop-root` 隔离与登出） |
| OCI Osaka 原生 `linux/arm64` 构建 + CLI 冒烟 + Compose/PyYAML 审计 | `PASS` | `shoppilot/backend-java:bootstrap-admin-batch07`（483MB），CLI 8/8，Compose & PyYAML 全部通过 |
