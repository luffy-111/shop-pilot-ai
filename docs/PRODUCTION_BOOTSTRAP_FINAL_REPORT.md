# ShopPilot AI 生产一次性双管理员初始化工具最终验收报告

- **日期**：2026-12-10
- **批次**：Batch 07（双管理员原子初始化升级、`SYSTEM_ADMIN` 前端登录隔离、真实 MySQL 8.0.46 集成与 ARM64 全量验收）
- **最终验收结论**：`ENGINEERING=CLOSED`
- **生产状态**：`PRODUCTION_BOOTSTRAP=NOT_EXECUTED`、`PRODUCTION_ACCOUNT_CREATION=NOT_AUTHORIZED`

---

## A. Git 基线与变更范围

- **本地基线**：`main` / `ba92ef0ee8ada6d0ceb64f0ac6d5d8a796db975a`（与 `origin/main` 一致）
- **本轮变更范围（未执行 commit / push / reset / clean / stash）**：
  - 后端双管理员 Bootstrap 改造：`BootstrapRequest.java`、`BootstrapResult.java`、`MerchantBootstrapService.java`、`BootstrapCliArgs.java`、`BootstrapPasswordReader.java`、`MerchantBootstrapApplication.java`
  - 后端测试更新与新增：`BootstrapCliArgsAndPasswordReaderTests.java`、`MerchantBootstrapServiceTests.java`、`AuthBootstrapIT.java`、新增 `AuthDualRoleLoginIT.java`
  - 前端 `SYSTEM_ADMIN` 角色区分与隔离：`frontend/src/stores/auth.ts`、`frontend/src/router/index.ts`、`frontend/src/views/auth/LoginView.vue`、新增 `frontend/src/views/admin/SystemAdminView.vue`、`frontend/package.json`
  - 前端新增测试：`frontend/tests/unit/auth-routing.test.ts`、`frontend/tests/dual-role-auth.spec.ts`
  - 文档更新：`docs/PRODUCTION_BOOTSTRAP.md`、`docs/PRODUCTION_BOOTSTRAP_FINAL_REPORT.md`、`docs/DEPLOYMENT.md`、`deploy/README.md`

未放宽任何后端业务 API 权限，未修改生产 `deploy/.env` 或数据库迁移文件。

---

## B. 真实 MySQL 8.0.46 + 隔离 Redis 集成测试

| 项目 | 实测结果 |
| --- | --- |
| 执行状态 | **`PASS`（13 / 13 通过，0 失败 / 0 错误 / 0 跳过）** |
| 隔离测试环境 | OCI Osaka 独立容器 `shoppilot-auth-it-mysql`（`mysql:8.0.46`，`+00:00`，V001～V004 15 表，`shop_pilot_auth_test`）+ 独立容器 `shoppilot-auth-it-redis`（`redis:7.4.12-alpine`，DB 15），独立卷与独立桥接网络，仅绑定 `127.0.0.1` 并经临时 SSH 隧道连接 |
| `AuthBootstrapIT` | **12 / 12 PASS**（75.83s）：三实体原子创建、双独立 `BCrypt(12)` 哈希、`SYSTEM_ADMIN` `merchant_id=NULL`、日志零明文/零哈希、双表非空拒绝、重复执行拒绝、商户编码/商户管理员用户名/超管用户名唯一约束冲突整体回滚、异常写入回滚、外部 `GET_LOCK` 并发拦截、双线程竞态唯一胜出、最小 Spring 上下文隔离 |
| `AuthDualRoleLoginIT` | **1 / 1 PASS**（42.94s）：端到端真实 HTTP 验证 `MERCHANT_ADMIN` 与 `SYSTEM_ADMIN` 分别登录、错误密码 `401 LOGIN_FAILED`、未登录 `401 AUTH_REQUIRED`、`/api/v1/users/me` 身份核验、`MERCHANT_ADMIN` 访问 `/api/v1/merchants/me` `200`、`SYSTEM_ADMIN` 访问 `/api/v1/merchants/me` / `/api/v1/orders` / `/api/v1/products` 均返回 `403 MERCHANT_SCOPE_REQUIRED`、双角色登出后 Token 立即失效 |
| 测试前后数据状态与清理 | 测试前 `merchant=0`、`sys_user=0`；测试后 `merchant=0`、`sys_user=0`；临时容器、卷、网络、随机密码目录与隧道已全部清理 |

---

## C. 前端角色隔离测试与生产构建

- **前端单元测试（`npm run test:unit`）**：**9 / 9 PASS**（含 `auth-routing.test.ts` 双角色路由目标校验与既有 `sse.test.ts`）
- **前端生产构建（`npm run build`）**：**`PASS`**（`vue-tsc --noEmit` 0 错误，`vite build` 生成含 `SystemAdminView` 的生产静态产物）
- **Playwright 浏览器端到端测试（`dual-role-auth.spec.ts` + `merchant.spec.ts`）**：**10 / 10 PASS**（5.7s）
  - `qiang`（`MERCHANT_ADMIN`）登录进入 `/overview`，尝试访问 `/admin` 被重定向回 `/overview`，登出清除 `sessionStorage` 并撤销服务端会话。
  - `shop-root`（`SYSTEM_ADMIN`）登录进入 `/admin`，全过程 `/api/v1/merchants/me` 调用次数为 `0`，刷新保留会话不跳回 `/login`，尝试访问 `/overview`/`/orders`/`/products`/`/knowledge` 均被隔离重定向回 `/admin`，登出清除会话。
  - 既有 `merchant.spec.ts` 全部 8 项无回归。

---

## D. ARM64 Docker 候选镜像与 Compose 审计

- **构建节点**：OCI Osaka（`dev-server-osaka`，Ubuntu 24.04.1 `aarch64`，Docker `29.10.1`，Compose `v5.8.1`）
- **源码快照核对**：165 个干净文件，本地与远端 SHA-256 完全一致：`bb5f537e93003a06e4caf603265f2aaf58cacb7ecb5de7fe91425b65da2e46f1`
- **候选镜像**：`shoppilot/backend-java:bootstrap-admin-batch07`
  - Image ID：`sha256:979cd4dd732f873fa12bb3fb079e4d8e5d32571c4b38b21162ebfcc57c791619`
  - 平台与大小：`OS=linux`、`ARCH=arm64`、`482628829` 字节（`483MB`），构建耗时 `14s`
  - 原生产镜像 `shoppilot/backend-java:v1`（`sha256:cdeb36dc893b...`）与上一候选 `bootstrap-ba92ef0` 均未覆盖
- **ARM64 隔离容器 CLI 冒烟（`--network none`）**：**8 / 8 PASS**
  - `--help` 退出码 `0`（含 `--system-admin-username`，`WEB_STARTED=FALSE`）
  - 6 类禁用密码参数（`--password`/`-p`/`--admin-password`/`--merchant-admin-password`/`--system-admin-password`/`--password-hash`）全部退出码 `2`、`INVALID_ARGUMENT`、`LEAKED=FALSE`
  - 无 TTY 交互环境安全失败退出码 `2`（`INVALID_ARGUMENT`）
- **Docker Compose + PyYAML 6.0.1 审计**：`COMPOSE_DEFAULT_CONFIG_EXIT=0`、`COMPOSE_TOOLS_CONFIG_EXIT=0`、`DEFAULT_EXCLUDES_BOOTSTRAP=TRUE`、`TOOLS_INCLUDES_BOOTSTRAP=TRUE`、`PYYAML_AUDIT=PASS`

---

## E. 全量回归汇总

| 套件 / 验收项 | 状态 | 通过 / 总数 |
| --- | --- | ---: |
| Bootstrap 单元测试（CLI/密码 14 + 服务/锁 10 + 最小上下文 1） | `PASS` | 25 / 25 |
| `backend-java` 全量单元测试 + Maven `package` | `PASS` | 2425 / 2425 |
| 真实 MySQL 8.0.46 + 隔离 Redis 集成测试（`AuthBootstrapIT` + `AuthDualRoleLoginIT`） | `PASS` | 13 / 13 |
| 前端单元测试（`test:unit`） | `PASS` | 9 / 9 |
| 前端类型检查与生产构建（`vue-tsc` + `vite build`） | `PASS` | 1 / 1 |
| 前端 Playwright E2E（`dual-role-auth.spec.ts` + `merchant.spec.ts`） | `PASS` | 10 / 10 |
| ARM64 原生 Docker 构建 + `--network none` CLI 冒烟 | `PASS` | 9 / 9 |
| Docker Compose v5.8.1 + PyYAML 6.0.1 配置审计 | `PASS` | 1 / 1 |

---

## F. 最终验收结论

- **`ENGINEERING=CLOSED`**
- **`PRODUCTION_BOOTSTRAP=NOT_EXECUTED`**
- **`PRODUCTION_ACCOUNT_CREATION=NOT_AUTHORIZED`**
