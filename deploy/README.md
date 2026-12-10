# ShopPilot AI 部署工程

本目录包含 V1 目标环境（OCI 日本大阪、ARM64、Ubuntu 24.04、Docker Compose）的部署工程文件。

## 文件

| 路径 | 用途 |
| --- | --- |
| `compose.yaml` | 六个常驻服务（frontend、backend-java、agent-python、MySQL、Redis、Qdrant）及迁移/一次性初始化工具（`tools` profile） |
| `.env.example` | 部署环境变量模板，不含真实凭据 |
| `env.local.example` | 本地隔离验证模板，独立项目名和端口 |
| `nginx/nginx.conf` | SPA 回退、同源 `/api` 转发和 SSE 代理 |
| `scripts/migrate.sh` | 数据库对象检查、迁移前备份和按顺序执行 V001～V004 |
| `scripts/backup-mysql.sh` | 逻辑备份包装脚本 |
| `scripts/restore-mysql.sh` | 显式确认后的恢复包装脚本 |
| `../backend-java/Dockerfile` | Java 多阶段构建，非 root 运行 |
| `../agent-python/Dockerfile` | Python 多阶段构建，按 `uv.lock` 安装依赖 |
| `../frontend/Dockerfile` | Vue 构建 + Nginx 运行 |

完整部署说明、迁移步骤、备份恢复、ARM64 限制和 OCI 执行顺序见 [部署运维文档](../docs/DEPLOYMENT.md)；生产一次性双管理员初始化操作（`Merchant` + `MERCHANT_ADMIN` + `SYSTEM_ADMIN`）见 [生产一次性初始化操作说明](../docs/PRODUCTION_BOOTSTRAP.md)，最终工程验收报告见 [生产初始化工具最终验收报告](../docs/PRODUCTION_BOOTSTRAP_FINAL_REPORT.md)（`ENGINEERING=CLOSED`、`PRODUCTION_BOOTSTRAP=NOT_EXECUTED`、`PRODUCTION_ACCOUNT_CREATION=NOT_AUTHORIZED`）。

`mysql-schema-check` 是默认启动门禁；V001～V004 未就绪时 backend-java 和 frontend 不会启动。`backend-java`、`agent-python`、`frontend` 与 `merchant-bootstrap` 当前共用 `SHOPPILOT_IMAGE_TAG`，升级发布与回滚前须确保三端镜像标签对齐并仅以 `--no-deps` 重建变更服务（详见 [部署运维文档](../docs/DEPLOYMENT.md#9-版本更新与回滚) 与 [生产一次性初始化操作说明](../docs/PRODUCTION_BOOTSTRAP.md)）。

## 快速检查

```powershell
cd D:\Project\shop-pilot-ai
Copy-Item deploy/.env.example deploy/.env
# 填写 deploy/.env 中的空值，禁止提交该文件
docker compose -f deploy/compose.yaml config
```

本机当前未安装 Docker，容器构建和 Compose 运行验证均记录为 `NOT_RUN`；不得把静态检查描述为容器验收通过。生产历史继承、知识库和真实 Provider 默认关闭，Phase 10 仍为 `NOT_READY`，Phase 11 Stage 3 仍为 `OPEN`。