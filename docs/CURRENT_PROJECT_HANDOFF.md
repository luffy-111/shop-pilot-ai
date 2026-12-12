# ShopPilot AI 当前交接

更新于 2026-12-12（Asia/Shanghai）。

| 项目 | 当前检查点 |
| --- | --- |
| 上次完整验收版本 | V1 Limited Release，基线 `5fbc533455b1e5b6ae5544ac0415839fd99ef9f9` |
| V1.1.0 Repair 部署版本 | **`137b09ed4253a26de1eb342ece68d188113242db`**（`fix(v1.1.0): improve RAG grounding and execution tool details`） |
| 本地 `main` 与 GitHub `origin/main` | 已同步至 `137b09ed4253a26de1eb342ece68d188113242db` 及其最终报告收口提交 |
| OCI 主仓库与实际运行制品 | `/opt/shoppilot` 仍保留 V1（`5fbc533`），`/opt/shoppilot-v11-7692aff/repo` 仍保留原 V1.1.0（`7692aff`）。现网 `shoppilot-agent` 与 `shoppilot-backend` 运行于 `/opt/shoppilot-v11-137b09e/repo`（`137b09e`），六项 Native 服务全部 `active` |
| 正式标签 | 旧 `v0.1.0` 已核对。`v1.0.0` 与 `v1.1.0` 留待 R2 空行/CRLF 正则修复复验后由负责人决定 |
| 数据边界 | MySQL `shop_pilot_v1_release`、Redis DB 14、Qdrant `shoppilot_knowledge_release_v1`、原件 `/var/lib/shoppilot/knowledge-release-v1` |
| 生产配置 | `/etc/shoppilot/shoppilot-release-v1.env` 叠加在 `/etc/shoppilot/shoppilot-native.env` 之后（哈希未变动） |
| 当前 Provider | DeepSeek Chat `deepseek-flash`（`https://api.deepseek.com`，关闭 Thinking），保留千问 `text-embedding-v4` 1024 维独立凭据，Reranker 与混合检索关闭；本轮公网实测消耗 DeepSeek Chat `17/24` 次、Qwen Embedding `3/3` 次（输入 23,567 / 输出 1,043 Token，0 自动重试） |

Batch 01 快速路径、Batch 02 商品与订单只读工具、DeepSeek 与 Catalog 语义修复，以及 V1.1.0 Repair（`137b09ed4253a26de1eb342ece68d188113242db`）均已部署至 OCI Osaka。公网双角色登录、Execution 11/13/14/15/18/19/21 的 `tool_names` 及前端展示、A1/A2/A3 真实 DeepSeek 工具调用、R1 原文问答与 R3 无证据拒答均已通过。Typed v3、多轮历史、混合检索和重排保持关闭。

本轮部署前生产备份位于 `/var/backups/shoppilot-release-gate/v1.1.0-repair-pre-20261212T110431Z`（含 15 表 MySQL 备份、旧 JAR、前端 dist、systemd/nginx 配置及哈希清单），此前备份 `/var/backups/shoppilot-release-gate/v1.1.0-pre-20261212T094103Z-7d57eb5c` 与全部 Docker 回滚资产继续保留。应用回滚步骤：先排空在途执行，再将 `shoppilot-agent` / `shoppilot-backend` 的 `96-v1.1.0-artifact.conf` 恢复指向 `/opt/shoppilot-v11-7692aff/repo`（或按 Runbook 回滚至 V1），`systemctl daemon-reload` 并按序重启。详情见 [V1.1.0 发布报告](V1_1_0_RELEASE_REPORT.md) 与 [V1.1.0 修复报告](V1_1_0_REPAIR_REPORT.md)。

当前剩余问题与后续建议：
1. **R2（`知识库：本店退货规则是什么？`，Execution 23）在生产环境仍误拒答**（`RAG_LIVE_ACCEPTANCE = PARTIAL`）：已零成本离线复现根因为 `agent-python/app/knowledge/answering.py` 第 44 行 `_RETURN_POLICY` 仅匹配单个 `\n`，未兼容生产 Markdown 标题后空行与 CRLF（`# 退货规则\r\n\r\n顾客自签收...`）。需负责人批准一行正则小修复、部署及 1 次 Embedding + 2 次 Chat 的复验预算。
2. **订单口语触发缺口（Execution 20）**：`看看我店铺的订单` 未命中 `catalog_router.py` 的 `_ORDER_CATALOG_SIGNAL`，可在后续迭代补齐正则与回归。
3. Phase 11 Stage 3（`OPEN`）、Phase 10 生产启用（`NOT_READY`）与正式 Tag 创建继续等待负责人独立决策。
