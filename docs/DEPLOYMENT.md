# ShopPilot AI V1 部署运维文档

**日期：2026-12-06**
**范围：Deployment Prep（部署工程准备）**
**结论：部署工程文件已准备；本机无 Docker，容器构建和 Compose 运行验证均为 `NOT_RUN`。未执行服务器部署。**

## 1. 部署状态与边界

本轮只准备可复现的容器化构建和部署编排，不执行实际部署：

- 不连接 OCI，不修改 OCI 配置。
- 不配置域名、HTTPS、公网端口或中转网络。
- 不调用真实 Qwen、Embedding 或 Rerank Provider。
- 不启用历史继承，不改变 Phase 10 / Phase 11 门禁状态。
- 不修改 Java/Python 业务代码、V003/V004 或生产默认功能开关。
- 不执行 Git Commit 或 Push。

当前状态保持不变：

| 项目 | 状态 |
| --- | --- |
| Integration 01 | `PASS` |
| Integration 02 | `PARTIAL` |
| Integration 03 Stage A/B | `PASS` |
| Integration 04 | `CLOSED` |
| Phase 11 Stage 3 | `OPEN` |
| Phase 10 生产启用 | `NOT_READY` |
| Runtime 原会话恢复治理 | P1 `CLOSED`，见 [独立验收记录](PHASE11_AGENT_PLAN.md#runtime-recovery-p1-实施验收) |
| 历史继承 | 默认关闭 |
| 知识库、检索、重排、真实 Worker | 默认关闭 |

## 2. 部署架构

```text
浏览器
  │ HTTP :80
  ▼
frontend / Nginx
  ├─ /             → Vue 静态资源 + SPA 回退
  └─ /api/         → backend-java:8080（Authorization 原样转发，SSE 不缓冲）
                       ├─ mysql:3306
                       ├─ redis:6379
                       └─ agent-python:8000
                            └─ 127.0.0.1:6333 → qdrant（共享 Agent 网络命名空间）

共享卷：knowledge-data → Java /data/knowledge、Python /data/knowledge
持久卷：mysql-data、redis-data、qdrant-data、knowledge-data
```

网络：

- `web`：frontend 与 backend-java。
- `internal`：backend-java、agent-python、MySQL、Redis、迁移工具。
- Qdrant 不单独接入网络，而是共享 agent-python 的网络命名空间，使 Python 能以 `127.0.0.1:6333` 访问 Qdrant。
- 只有 frontend 发布主机端口；MySQL、Redis、Qdrant、Java、Python 均不发布端口。
- `internal` 网络未设置 `internal: true`，因为启用真实 Provider 时 Python 需要出站 HTTPS；其不可从公网直接访问，且没有发布端口。

现有 `deploy/qdrant/compose.yaml` 保留为 Qdrant 单独开发/验收用途；生产 Compose 使用本目录中的 Qdrant 服务，不修改原文件。

### 为什么 Qdrant 与 Python 共享网络命名空间

现有 `QdrantSettings` 只允许 HTTPS 源地址或回环 HTTP 源地址，这是已冻结的安全边界。Docker Compose 中普通服务名 `http://qdrant:6333` 不属于回环，会触发配置拒绝。当前不修改 Python 业务代码，也不降低该边界，因此让 Qdrant 作为 agent-python 的网络命名空间侧车运行：

- Python 使用 `QDRANT_URL=http://127.0.0.1:6333`，满足现有校验。
- Qdrant 仍只在内部网络可达，不发布主机端口。
- 代价是 Qdrant 与 agent-python 生命周期耦合；重启时建议同时重建两者：`docker compose up -d --force-recreate agent-python qdrant`。
- 未来如需解耦，应由负责人批准 Qdrant TLS 或调整 Qdrant URL 策略，不在本轮擅自修改。

## 3. 镜像与构建

| 组件 | 构建镜像 | 运行镜像 | 说明 |
| --- | --- | --- | --- |
| Java | `maven:3.9.15-eclipse-temurin-17` | `eclipse-temurin:17.0.18_8-jre-noble` | 多阶段，JRE 非 root 运行 |
| Python | `ghcr.io/astral-sh/uv:0.9.1-python3.11-bookworm-slim` | `python:3.11.14-slim-bookworm` | 按 `uv.lock` 执行 `uv sync --frozen --no-dev` |
| Vue/Nginx | `node:24.15.0-bookworm-slim` | `nginx:1.29.3-alpine` | `npm ci` 后构建静态资源 |
| MySQL | — | `mysql:8.0.46` | 固定版本，UTC 会话，utf8mb4 |
| Redis | — | `redis:7.4.12-alpine` | AOF、密码、noeviction |
| Qdrant | — | `qdrant/qdrant:v1.20.2` | 与冻结版本一致 |
| 共享卷初始化 | — | `alpine:3.22.1` | 仅用于 chown/chmod 知识卷 |

所有镜像使用明确版本，不使用 `latest`。

### Java 镜像

- 构建阶段执行 `mvn -Dmaven.test.skip=true package`，生成 `backend-java-0.0.1-SNAPSHOT.jar`。
- 运行阶段只安装 `curl` 用于健康检查，创建 UID/GID `10001` 的 `shoppilot` 用户。
- JVM 使用容器内存百分比：初始 25%，最大 75%；开启 OOM 退出以便重启。
- 健康检查使用项目已开放的 `GET /actuator/health`。
- 未写入数据库密码、Provider Key 或内部认证密钥。

### Python 镜像

- 运行依赖只来自现有 `pyproject.toml` 和 `uv.lock`，未升级版本。
- 不复制 `.venv`、缓存、测试、评估脚本或日志。
- 运行阶段为非 root 用户 UID/GID `10001`。
- 健康检查使用既有 `GET /health`。
- 入口脚本只在 `KNOWLEDGE_INDEX_ENABLED=true` 时等待 Qdrant 回环端口；默认关闭时不等待。
- `uvicorn --timeout-graceful-shutdown 30` 配合 Compose `stop_grace_period: 45s`。

### Vue/Nginx 镜像

- 使用 `npm ci` 和现有 `package-lock.json`。
- 构建只执行 `npm run build`，不注入 Mock 模式。
- 生产包已检查不包含 `merchant-demo`、`demo-only`、`DD-DEMO`、演示文档名或演示商家名。
- Nginx 托管 `dist/`，Vue Router 回退到 `index.html`。
- `/api/` 同源转发到 `backend-java:8080`，不暴露 Python 内部接口。
- `/api/` 禁用代理缓冲、请求缓冲和缓存，`proxy_read_timeout 220s`，覆盖 Java 180 秒执行期限。
- `client_max_body_size 12m`，覆盖 10 MiB 知识文档和 multipart 开销。

### 构建命令

```powershell
# 单架构本地构建（需要 Docker）
docker buildx build --platform linux/amd64 -t shoppilot/backend-java:local -f backend-java/Dockerfile backend-java --load
docker buildx build --platform linux/amd64 -t shoppilot/agent-python:local -f agent-python/Dockerfile agent-python --load
docker buildx build --platform linux/amd64 -t shoppilot/frontend:local -f frontend/Dockerfile . --load

# ARM64 交叉构建（需要 QEMU；禁止推送）
docker buildx build --platform linux/arm64 -t shoppilot/backend-java:arm64 -f backend-java/Dockerfile backend-java --load
docker buildx build --platform linux/arm64 -t shoppilot/agent-python:arm64 -f agent-python/Dockerfile agent-python --load
docker buildx build --platform linux/arm64 -t shoppilot/frontend:arm64 -f frontend/Dockerfile . --load
```

## 4. 环境变量与密钥

模板：`deploy/.env.example`（生产）与 `deploy/env.local.example`（本地隔离）。

```powershell
Copy-Item deploy/.env.example deploy/.env
# 填写空值；deploy/.env 已被 Git 忽略
```

必须由部署负责人注入：

- `MYSQL_ROOT_PASSWORD`
- `MYSQL_APP_PASSWORD`
- `REDIS_PASSWORD`
- `QDRANT_API_KEY`
- `PYTHON_TO_JAVA_SERVICE_KEY`
- `JAVA_TO_PYTHON_SERVICE_KEY`

可选，仅在单独授权后填写：

- `LLM_API_KEY`
- `KNOWLEDGE_EMBEDDING_API_KEY`
- `KNOWLEDGE_RERANK_API_KEY`
- `KNOWLEDGE_SOURCE_PROOF_KEY`

关键变量映射：

| 变量 | 使用方 | 说明 |
| --- | --- | --- |
| `DB_HOST` / `DB_PORT` / `DB_NAME` / `DB_USERNAME` / `DB_PASSWORD` | Java | Compose 内固定 MySQL 服务名和最小权限账号 |
| `REDIS_HOST` / `REDIS_PORT` / `REDIS_USERNAME` / `REDIS_DATABASE` / `REDIS_PASSWORD` | Java | 独立 Redis 实例，默认 DB 0；用户名按 ACL 需要填写 |
| `PYTHON_AGENT_BASE_URL` | Java | `http://agent-python:8000` |
| `JAVA_INTERNAL_BASE_URL` | Python | `http://backend-java:8080` |
| `PYTHON_TO_JAVA_SERVICE_KEY` / `JAVA_TO_PYTHON_SERVICE_KEY` | 双向 | 必须非空且互不相同 |
| `J01_WORKER_MODE` | 双向 | 默认 `mock`；`real` 需单独授权 |
| `J01_SEMANTIC_MODE` | 双向 | 默认 `rules` |
| `J01_CONTEXT_ENABLED` | 双向 | 默认 `false` |
| `EXECUTION_AGENT_CONTEXT_HISTORY_ENABLED` | Java | 映射 `EXECUTION_AGENT_CONTEXT_HISTORYENABLED`，默认 `false` |
| `EXECUTION_AGENT_RUNTIME_ENABLED` | Java | 默认 `false` |
| `EXECUTION_RECOVERY_ENABLED` | Java | 默认 `false` |
| `KNOWLEDGE_INDEX_ENABLED` | 双向 | 默认 `false` |
| `KNOWLEDGE_RETRIEVAL_ENABLED` | Java | 默认 `false` |
| `KNOWLEDGE_ANSWER_ENABLED` | 双向 | 默认 `false` |
| `KNOWLEDGE_STORAGE_ROOT` | 双向 | `/data/knowledge` |
| `QDRANT_ENABLED` | Python | 默认 `false` |
| `QDRANT_URL` | Python | Compose 固定为 `http://127.0.0.1:6333` |
| `QDRANT_COLLECTION` / `QDRANT_INDEX_CONFIG_ID` / `QDRANT_DENSE_SIZE` | 双向 | 与已冻结知识配置一致 |
| `QDRANT_SPARSE_PROFILE_ID` | Python | 混合检索启用时配置 |
| `KNOWLEDGE_EMBEDDING_API_KEY` / `KNOWLEDGE_RERANK_API_KEY` | Python | 默认空，启用前单独授权 |
| `KNOWLEDGE_SOURCE_PROOF_KEY` | Python | 32 字节 base64url，检索启用时必填 |

要求：

- 示例文件只含占位或空值。
- 不提交 `deploy/.env` 或任何真实凭据。
- 不读取或复用当前 Windows 用户级环境变量中的真实 Provider Key。
- 不执行 `docker compose config` 后输出包含真实密钥的展开配置。
- 生产历史继承继续默认关闭；知识库启用不因部署文件存在而自动获得资格。

生成内部密钥示例：

```powershell
openssl rand -hex 32
python -c "import secrets; print(secrets.token_urlsafe(48))"
```

## 5. 数据库初始化与迁移

既有迁移：

- `database/migrations/V001__initial_schema.sql`：10 张基础表。
- `V002__add_execution_source.sql`：`agent_execution.execution_source`。
- `V003__add_agent_tool_receipt.sql`：`agent_tool_receipt`。
- `V004__add_trusted_turn_context.sql`：4 张表、2 个不可变触发器和 CHECK 更新。

不修改、不重写、不重复执行既有迁移。MySQL DDL 会隐式提交，不能按普通事务回滚。

### 场景 A：全新空数据库

1. 启动 MySQL（`MYSQL_DATABASE=shop_pilot`）。
2. 运行 `migrate.sh --check`，确认 V001～V004 均为 pending。
3. 准备备份目录；`--apply` 会先写逻辑备份。
4. 运行 `migrate.sh --apply`，按 V001 → V002 → V003 → V004 顺序执行。
5. 脚本创建最小权限应用用户 `shop_pilot_app`，仅授予 `SELECT, INSERT, UPDATE, DELETE`。
6. 脚本执行对象级 post-check；任一步失败即停止，不继续后续迁移。
7. `mysql-schema-check` 是默认启动门禁，使用 `migrate.sh --require-ready` 校验 V001～V004 对象；不通过时 backend-java 和 frontend 不会启动。

初始商家和账号：

- 不提供自助注册。
- 不使用演示数据作为生产初始数据。
- 商家与账号（含首个正式商户、`MERCHANT_ADMIN` 与 `SYSTEM_ADMIN`）必须由负责人使用独立的一次性生产初始化工具 `com.shoppilot.bootstrap.MerchantBootstrapApplication`（Compose `tools` profile 服务 `merchant-bootstrap`）在同一原子事务中按受控流程创建，完整操作、安全密码输入、角色权限隔离、成功确认与失败处理见 [生产一次性初始化操作说明](PRODUCTION_BOOTSTRAP.md)，工程验收证据见 [生产初始化工具最终验收报告](PRODUCTION_BOOTSTRAP_FINAL_REPORT.md)（`ENGINEERING=CLOSED`、`PRODUCTION_BOOTSTRAP=NOT_EXECUTED`、`PRODUCTION_ACCOUNT_CREATION=NOT_AUTHORIZED`）。
- `password_hash` 由初始化工具复用已批准的 `BCryptPasswordEncoder`（cost 12）生成，禁止明文、禁止自行实现哈希或管理盐、禁止通过命令行参数传递密码。
- 初始化工具运行在独立最小非 Web Spring 上下文，不启动 HTTP/Redis/Agent Runtime，不影响正在运行的 `backend-java` 容器；并在连接级 MySQL 命名锁保护下检查 `merchant` 与 `sys_user` 均为空后原子提交。

### 场景 B：已有数据库迁移

1. 先运行 `migrate.sh --check`，只读取 `information_schema`，不写入。
2. 核对 V001 十张表、V002 列、V003 表、V004 四张表和两个触发器。
3. 完成逻辑备份，并在隔离数据库验证恢复。
4. 设置 `MIGRATION_CONFIRM=APPLY` 后执行 `--apply`。
5. 任一对象不匹配、迁移 SQL 失败或 post-check 失败时立即停止，不盲目重放。
6. V004 涉及不可变触发器和 CHECK 变更，失败后先检查对象状态，再按备份恢复方案处理。

Compose 命令：

```powershell
# 先启动基础设施
docker compose -f deploy/compose.yaml up -d mysql redis

# 只检查，不写入
docker compose -f deploy/compose.yaml --profile tools run --rm mysql-migrate --check

# 备份并应用；MIGRATION_CONFIRM 通过容器环境覆盖
docker compose -f deploy/compose.yaml --profile tools run --rm `
  -e MIGRATION_CONFIRM=APPLY mysql-migrate --apply
```

注意：`mysql-migrate` 不是默认启动服务。正常情况下先迁移，再启动 Java。

## 6. 持久化与备份恢复

### MySQL

- 命名卷 `mysql-data`。
- `mysqldump --single-transaction --quick --routines --events` 逻辑备份。
- 备份文件写入仓库根目录 `backups/`，已被 Git 忽略。
- 恢复前必须隔离目标，显式设置 `RESTORE_CONFIRM=YES`。
- 恢复后重新运行 `migrate.sh --check`，并核对应用健康。
- 如果恢复到新的 MySQL 实例，应用用户不会随逻辑备份自动恢复；确认迁移对象齐全后运行 `migrate.sh --apply` 以重建最小权限应用用户（已应用迁移不会重复执行 DDL）。

```powershell
./deploy/scripts/backup-mysql.sh
RESTORE_CONFIRM=YES ./deploy/scripts/restore-mysql.sh backups/mysql-<timestamp>.sql
```

### Redis

- 命名卷 `redis-data`，启用 AOF `everysec`。
- 登录 Token 默认两小时；Grant 正向/反向键 210000 ms、不续期。
- 内存上限 `768mb`，策略 `noeviction`；达到上限时写入失败，不静默淘汰会话。
- 恢复旧备份后，已过期键按 Redis 绝对过期时间丢弃；不得把过期 Grant 重新作为有效授权。
- 无法确认授权一致性时，清理本项目 Redis 命名空间并让用户重新登录；不得清空其他项目 Redis。

### Qdrant

- 命名卷 `qdrant-data`，固定 `qdrant/qdrant:v1.20.2`。
- 集合版本、向量维度 `1024`、稀疏 profile 与已冻结配置一致。
- 知识库默认关闭；不创建、不删除任何现有开发集合。
- Qdrant 健康检查使用容器内 `bash` 的 `/dev/tcp` 端口探测；当前未能在本机验证该镜像是否包含 `bash`，首次部署必须用 `docker compose ps` 复核。若镜像不含 `bash`，不得伪造健康状态，应改用经批准的健康检查方式。
- 快照建议通过 Qdrant HTTP API 在内部网络执行，示例：

```bash
# 在 agent-python 容器内执行；该容器与 Qdrant 共享回环网络命名空间
docker compose -f deploy/compose.yaml exec -T agent-python sh -c \
  'curl -fsS -X POST -H "api-key: $QDRANT_API_KEY" \
  "http://127.0.0.1:6333/collections/$QDRANT_COLLECTION/snapshots?wait=true"'

# 查看快照（同样在 agent-python 容器内）
docker compose -f deploy/compose.yaml exec -T agent-python sh -c \
  'curl -fsS -H "api-key: $QDRANT_API_KEY" \
  "http://127.0.0.1:6333/collections/$QDRANT_COLLECTION/snapshots"'
```

快照文件位于 Qdrant 容器的 `/qdrant/snapshots/`，复制到宿主机备份目录前先核对文件名；不得删除现有集合。

恢复前停止写入，先恢复 MySQL 元数据和知识原件，再恢复 Qdrant 快照，最后验证文档 READY 状态与点数量。任何不一致都不得直接公开为 READY；需要重新索引时必须另行申请 Provider 预算。

### 一致性恢复顺序

1. 停止 frontend/Java/Python 写入。
2. 恢复 MySQL 元数据。
3. 恢复共享知识原件目录。
4. 恢复 Qdrant 快照。
5. 启动依赖并核对文档、分块、点 ID 和来源证明。
6. 不一致文档标记 FAILED 并按批准流程重新索引。

## 7. Compose 服务与资源

| 服务 | 启动条件 | 资源上限（初始建议） | 持久化 |
| --- | --- | --- | --- |
| frontend | Java healthy | 128 MB / 0.25 CPU | 无 |
| backend-java | MySQL、Redis、Python healthy；schema-check 和知识卷初始化完成 | 2 GB / 1.25 CPU | knowledge-data |
| agent-python | 知识卷初始化完成 | 2 GB / 1.0 CPU | knowledge-data |
| mysql | — | 3 GB / 0.75 CPU | mysql-data |
| mysql-schema-check | MySQL healthy | 128 MB / 0.1 CPU | 无 |
| redis | — | 1 GB / 0.25 CPU | redis-data |
| qdrant | agent-python started | 3 GB / 0.5 CPU | qdrant-data |
| knowledge-init | 一次性 | 32 MB / 0.1 CPU | knowledge-data |
| mysql-migrate | 手动 profile | 256 MB / 0.25 CPU | backups 挂载 |

总计内存上限约 11.5 GB，CPU 上限约 4.45 核（包含一次性/门禁工具；允许少量超配）。目标服务器 4 OCPU / 24 GB，保留约 12 GB 给操作系统、页缓存、备份和峰值。该方案是初始建议，不是生产容量测试结论。

其他约束：

- 不启用 privileged，不挂载 Docker Socket。
- `no-new-privileges` 默认启用。
- 日志 json-file，单文件 10 MB，最多 3 个。
- MySQL、Redis 停止宽限期分别 60/30 秒；Java/Python 45 秒。
- 健康检查使用实际已有接口，不虚构 Actuator 路径。

## 8. 启动与检查

```powershell
cd D:\Project\shop-pilot-ai
Copy-Item deploy/.env.example deploy/.env
# 填写密钥，禁止提交

docker compose -f deploy/compose.yaml config > $null
docker compose -f deploy/compose.yaml build
docker compose -f deploy/compose.yaml up -d mysql redis
docker compose -f deploy/compose.yaml --profile tools run --rm mysql-migrate --check
# 备份并迁移
docker compose -f deploy/compose.yaml --profile tools run --rm `
  -e MIGRATION_CONFIRM=APPLY mysql-migrate --apply
docker compose -f deploy/compose.yaml up -d
docker compose -f deploy/compose.yaml ps
```

`backend-java` 依赖 `mysql-schema-check` 成功完成；若 V001～V004 未就绪，业务服务会拒绝启动，避免把空库误判为可用。

状态检查：

```powershell
docker compose -f deploy/compose.yaml ps
docker compose -f deploy/compose.yaml logs --tail=200 backend-java
docker compose -f deploy/compose.yaml logs --tail=200 agent-python
curl.exe -fsS http://127.0.0.1:${SHOPPILOT_HTTP_PORT}/healthz
```

SSE 验证只能使用零付费受控替身，不得调用真实 Qwen、Embedding 或 Rerank。检查项包括：

- `POST /api/v1/chat/stream` 返回 `text/event-stream`。
- 响应不被 Nginx 缓冲，事件按到达顺序可见。
- `Authorization` 和 `X-Request-ID` 保留。
- Java Finish 提交后前端才展示正文和引用。
- 断开连接不自动重发原提问。

## 9. 版本更新与回滚

### 共享 `SHOPPILOT_IMAGE_TAG` 约束与双管理员版本发布计划（待单独授权，尚未执行）

`deploy/compose.yaml` 中 `backend-java`、`agent-python`、`frontend` 与 `merchant-bootstrap` 四个服务当前共用同一个环境变量 `${SHOPPILOT_IMAGE_TAG:-v1}`。在双管理员初始化与前端 `SYSTEM_ADMIN` 角色隔离版本中，代码变更同时覆盖 **`backend-java`** 与 **`frontend`**，**`agent-python` 无代码变更**。

为避免因单服务切换标签导致未变更服务缺失镜像标签，或因漏发新版 `frontend` 导致 `SYSTEM_ADMIN` 无法登录，未来获得正式授权后须按以下顺序发布（以下命令均为未来计划操作，当前尚未在生产执行）：

1. 备份 MySQL、知识原件和 Qdrant，并为当前线上镜像保留回滚标签：
   ```bash
   docker tag shoppilot/backend-java:v1 shoppilot/backend-java:rollback-v1
   docker tag shoppilot/frontend:v1 shoppilot/frontend:rollback-v1
   docker tag shoppilot/agent-python:v1 shoppilot/agent-python:rollback-v1
   ```
2. 在 OCI Osaka（原生 ARM64）构建新版本 Java 与 Frontend 镜像，并为未变更的 `agent-python:v1` 创建一致的新版本别名标签：
   ```bash
   cd /opt/shoppilot
   docker build --platform linux/arm64 -t shoppilot/backend-java:<RELEASE_TAG> -f backend-java/Dockerfile backend-java
   docker build --platform linux/arm64 -t shoppilot/frontend:<RELEASE_TAG> -f frontend/Dockerfile .
   docker tag shoppilot/agent-python:v1 shoppilot/agent-python:<RELEASE_TAG>
   ```
3. 先执行迁移检查（如无新迁移，记录检查结果），并在修改 `deploy/.env` 中的 `SHOPPILOT_IMAGE_TAG` 前确认三个服务镜像标签全部存在：
   ```bash
   for svc in backend-java frontend agent-python; do
     docker image inspect "shoppilot/${svc}:<RELEASE_TAG>" --format '{{.RepoTags}} {{.Os}}/{{.Architecture}} {{.Id}}'
   done
   ```
4. 将 `deploy/.env` 中的 `SHOPPILOT_IMAGE_TAG` 更新为 `<RELEASE_TAG>` 后，仅通过 `--no-deps` 重建 `backend-java` 与 `frontend`，**不重建或重启 `mysql`、`redis`、`qdrant`、`agent-python`**：
   ```bash
   docker compose -f deploy/compose.yaml --env-file deploy/.env up -d --no-deps backend-java frontend
   ```
5. 分别核验 `backend-java` 与 `frontend` 健康状态、双角色登录与基础业务（其余 4 个容器保持原运行实例不变）：
   ```bash
   docker compose -f deploy/compose.yaml --env-file deploy/.env ps
   docker compose -f deploy/compose.yaml --env-file deploy/.env exec -T backend-java curl -fsS http://127.0.0.1:8080/actuator/health
   docker compose -f deploy/compose.yaml --env-file deploy/.env exec -T frontend wget -qO- http://127.0.0.1/healthz
   ```

应用回滚（待需要时执行）：

- 仅回滚应用镜像 tag，不回滚数据库 DDL 或已提交的初始化业务记录。
- 先核实 `shoppilot/backend-java:v1`、`shoppilot/frontend:v1`、`shoppilot/agent-python:v1`（或 `rollback-v1`）均完整存在，将 `deploy/.env` 中的 `SHOPPILOT_IMAGE_TAG` 恢复为原回滚标签，再仅通过 `--no-deps` 重建 `backend-java` 与 `frontend`：
  ```bash
  docker compose -f deploy/compose.yaml --env-file deploy/.env up -d --no-deps backend-java frontend
  ```
- 回滚后分别复核 `backend-java`（`/actuator/health`）与 `frontend`（`/healthz`）健康状态。
- 若新版本已改变数据库结构，旧镜像可能不兼容，必须先评估并恢复备份。
- 不使用 `docker compose down -v` 或删除数据卷回滚。
- 不删除 Qdrant 集合作为回滚手段。

## 10. ARM64 兼容性

目标：`linux/amd64` 与 `linux/arm64`。

已确认的公开信息：

- `maven:3.9.15-eclipse-temurin-17` 为多架构镜像。
- `eclipse-temurin:17.0.18_8-jre-noble` 提供 arm64 manifest。
- `python:3.11.14-slim-bookworm`、`node:24.15.0-bookworm-slim`、`nginx:1.29.3-alpine` 为多架构镜像。
- `mysql:8.0.46`、`redis:7.4.12-alpine`、`qdrant/qdrant:v1.20.2` 提供 arm64 manifest。
- `uv.lock` 包含 `grpcio`、`jiter`、`uvloop`、`numpy`、`httptools` 等 Python 3.11 manylinux aarch64 wheel 条目。
- Qdrant ARM64 存在已知 jemalloc 页面尺寸问题报告，仍需真实 ARM64 启动验证。

本轮验证状态：

| 验证 | 状态 |
| --- | --- |
| 基础镜像公开 ARM64 Manifest | 已查公开资料，**非本机实测** |
| AMD64 镜像构建 | `NOT_RUN`（本机无 Docker） |
| ARM64 交叉构建 | `NOT_RUN`（本机无 Docker/QEMU） |
| 多架构 Manifest 检查 | `NOT_RUN`（无法执行 buildx imagetools） |
| AMD64 容器启动 | `NOT_RUN` |
| ARM64 模拟运行 | `NOT_RUN` |
| ARM64 原生运行 | `NOT_RUN` |

不得把公开 manifest 信息描述为 ARM64 原生运行通过。

## 11. 本地隔离验证

计划使用：

- 独立 `COMPOSE_PROJECT_NAME=shoppilot-local`。
- 独立端口 `SHOPPILOT_HTTP_PORT=8088`。
- 独立命名卷。
- 合成商家、商品、订单和文档。
- 零付费 SSE 替身。

若构建环境具备 Docker，建议命令：

```powershell
Copy-Item deploy/env.local.example deploy/.env.local
# 填写测试专用空值；不得复用开发数据库或真实 Provider Key
$compose = "docker compose -p shoppilot-local --env-file deploy/.env.local -f deploy/compose.yaml"
Invoke-Expression "$compose config"
Invoke-Expression "$compose build"
Invoke-Expression "$compose up -d mysql redis"
Invoke-Expression "$compose --profile tools run --rm mysql-migrate --check"
Invoke-Expression "$compose --profile tools run --rm -e MIGRATION_CONFIRM=APPLY mysql-migrate --apply"
Invoke-Expression "$compose up -d"
Invoke-Expression "$compose ps"
```

结束后只清理本项目资源：

```powershell
Invoke-Expression "$compose down"
# 仅在确认数据为合成测试数据后，才允许删除本项目命名卷
```

禁止 `docker system prune`、删除其他项目卷或清空现有开发 Redis/MySQL。

本轮实际结果：

| 项目 | 结果 |
| --- | --- |
| Compose YAML 语法解析 | **PASS**（PyYAML） |
| Compose 静态约束检查 | **PASS**（仅 frontend 发布端口、无 privileged、无 Docker Socket、镜像固定 tag） |
| Shell 脚本语法 `sh -n` | **PASS** |
| 迁移门禁 `--require-ready` 流程 | **PASS**（使用临时假 mysql 客户端验证 ready=0、pending=6；非真实数据库迁移） |
| Nginx 配置语法 `nginx -t` | `NOT_RUN`（本机无 Nginx/Docker） |
| `uv lock --check` | **PASS**（48 packages） |
| Java Maven 离线打包（跳过测试） | **PASS**，生成 42 MB 可执行 JAR |
| 前端类型检查、构建、SSE 测试、Playwright | 复用 V1 证据，**PASS** |
| Docker 镜像构建 | `NOT_RUN` |
| Dockerfile lint（hadolint） | `NOT_RUN`（本机无 hadolint/Docker） |
| `docker compose config` | `NOT_RUN` |
| 服务健康、MySQL 迁移、Redis、Qdrant | `NOT_RUN` |
| 登录、业务冒烟、SSE 代理 | `NOT_RUN` |
| 清理隔离资源 | `NOT_RUN`（未创建） |

未执行 `docker prune`、未删除任何开发数据卷、未修改 Docker Desktop 或宿主机配置。

## 12. 安全检查

- 仅 Web 入口发布端口。
- MySQL、Redis、Qdrant、Java、Python 不发布主机端口。
- 容器不使用 privileged，不挂载 Docker Socket。
- Java/Python 使用 UID/GID 10001 非 root 用户。
- 知识卷初始权限 0750，仅应用 UID 可写。
- 部署模板不包含真实凭据。
- 生产包已检查不含 Mock 凭据或演示数据。
- Nginx 转发保留 Authorization，不暴露 Python 内部接口。
- SSE 禁止代理缓冲和缓存。
- Redis 使用密码和 `noeviction`。
- Qdrant 使用 API Key，且只在内部网络可达。
- 历史继承、真实 Worker、知识库和重排默认关闭。

仍需在真实环境复核：

- Docker 守护进程权限和防火墙。
- OCI 安全列表、Ubuntu UFW/nftables。
- 未来域名、HTTPS、中转和公网入口。
- 镜像漏洞扫描和基础镜像更新策略。
- 密钥轮换和备份加密。

## 13. 未来 OCI 正式部署顺序

在获得独立部署授权后，建议顺序：

1. 创建或确认 OCI A1.Flex 实例、200 GB 引导卷和 Ubuntu 24.04。
2. 安装 Docker Engine 与 Compose 插件，验证 ARM64 镜像 manifest。
3. 配置非 root 部署用户、SSH 密钥、防火墙和安全列表。
4. 准备目录：应用代码、`deploy/.env`、`backups/`、知识原件。
5. 拉取或本地加载三个 ARM64 应用镜像。
6. 启动 MySQL/Redis/Qdrant，执行迁移检查和备份。
7. 执行迁移，创建最小权限应用用户。
8. 启动 Java/Python/frontend，验证 `/healthz`、登录、基础业务和 SSE。
9. 配置域名、HTTPS 和中转网络（当前未实施）。
10. 完成检索质量、容量、备份恢复和安全复核后，再讨论生产 RAG 启用。

## 14. 当前阻塞项与完成度

| 项目 | 状态 |
| --- | --- |
| Deployment Prep | 工程配置与脚本交付完成 |
| Docker 镜像实际构建 | `NOT_RUN`，本机无 Docker |
| Docker Compose 实际运行 | `NOT_RUN`，本机无 Docker |
| 数据库迁移及备份恢复实测 | `NOT_RUN`，未连接数据库 |
| ARM64 交叉构建与原生运行 | `NOT_RUN`，本机无 Docker/QEMU |
| OCI 实际部署 | `DEFERRED`，等待购买日本线路优化中转服务器 |
| 真实 Provider | 未调用，默认关闭 |
| Phase 10 生产启用 | 仍 `NOT_READY` |
| Phase 11 Stage 3 | 仍 `OPEN` |
| Integration 02 | 仍 `PARTIAL` |
| Integration 03 Stage A/B | `PASS` |
| Integration 04 | `CLOSED` |
| V1 Final | `CLOSED` |
| Runtime 恢复治理 | P1 `CLOSED`，已完成真实隔离联验 |

部署工程准备不等同于生产环境部署验收通过。生产 RAG 不会因部署文件完成而自动获得启用资格。

下一阶段需要：

- 提供具备 Docker Buildx/QEMU 的构建环境，执行 AMD64/ARM64 构建和最小启动验证。
- 提供隔离 MySQL/Redis/Qdrant 环境，执行迁移、备份恢复和 Compose 冒烟。
- 单独授权真实 Provider 和知识库启用，不得由部署准备自动推导。
- 完成域名、HTTPS、中转和 OCI 安全配置后再进行生产部署。
