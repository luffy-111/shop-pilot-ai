# ShopPilot AI 当前交接

更新于 2026-12-12（Asia/Shanghai）。

| 项目 | 当前检查点 |
| --- | --- |
| 上次完整验收版本 | V1 Limited Release，基线 `5fbc533455b1e5b6ae5544ac0415839fd99ef9f9` |
| V1.1.0 发布目标 | `7692affb529238e6002e3465c8d82d6f2f565eda` |
| 本地 `main` 与 GitHub `origin/main` | 均为原定 V1.1.0 SHA，发布记录为本地文档变更 |
| OCI 主仓库与实际运行制品 | `/opt/shoppilot` 仍为 V1 基线，保留用于应用回滚。公网由 `/opt/shoppilot-v11-7692aff/repo` 的原定 V1.1.0 制品服务，发布判定为 `PARTIAL` |
| 正式标签 | 旧 `v0.1.0` 已核对。`v1.0.0` 与 `v1.1.0` 留待公网门禁通过后建立 |
| 数据边界 | MySQL `shop_pilot_v1_release`、Redis DB 14、Qdrant `shoppilot_knowledge_release_v1`、原件 `/var/lib/shoppilot/knowledge-release-v1` |
| 生产配置 | `/etc/shoppilot/shoppilot-release-v1.env` 叠加在 `/etc/shoppilot/shoppilot-native.env` 之后 |
| 当前 Provider | DeepSeek Chat `deepseek-flash`，关闭 Thinking，保留千问 `text-embedding-v4` 1024 维和原有凭据。公网冒烟实测 15 次 DeepSeek Chat 和 1 次千问 Embedding |

Batch 01 快速路径、Batch 02 商品与订单只读工具、DeepSeek 与 Catalog 语义修复均已提交。隔离业务验收 A1–A8 和 RAG R1–R3 已归档。V1 已有 `get_sales_summary` 与 `search_store_knowledge`。V1.1.0 加入 `list_products`、`get_product_detail`、`list_orders` 和 `get_order_detail`。Typed v3、多轮历史、混合检索和重排保持关闭。

本地代码备份为 `D:\Project\shop-pilot-ai-backups\shoppilot-v1.1.0-pre-release.bundle`，远端生产备份为 `/var/backups/shoppilot-release-gate/v1.1.0-pre-20261212T094103Z-7d57eb5c`。原 V1 与 Docker 回滚资产继续保留。应用回滚入口及配置恢复顺序见 [增量发布 Runbook](V1_1_INCREMENTAL_RELEASE_RUNBOOK.md)。证据和未完成验收见 [V1.1.0 发布报告](V1_1_0_RELEASE_REPORT.md)。

下一项开发任务为在后续授权下关闭 V1.1.0 的两个公网验收缺口。执行详情缺少从已校验回执投影的 `tool_names`，可复用已持久化的执行 13、14 复验。V1 与 V1.1 的引文筛选均把“本店”纳入字面锚点，导致 P4 漏掉匹配的退货规则。先用现有片段离线复验，后续真实调用需单独授权。负责人选择本轮保留原定 SHA。Phase 11 Stage 3 和 Batch 03 继续等待独立任务。
