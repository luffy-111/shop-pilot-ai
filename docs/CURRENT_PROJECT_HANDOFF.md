# ShopPilot AI 当前交接

更新于 2026-12-12（Asia/Shanghai）。

| 项目 | 当前检查点 |
| --- | --- |
| 上次完整验收版本 | V1 Limited Release，基线 `5fbc533455b1e5b6ae5544ac0415839fd99ef9f9` |
| V1.1.0 最终运行版本 | Java Backend `137b09ed4253a26de1eb342ece68d188113242db` / Python Agent **`5a6d4802ff0b14b3573aeb8ae1a807a8ba103216`**（全部公网闭环通过，进入稳定维护期） |
| 本地 `main` 与 GitHub `origin/main` | 已同步至 `5a6d4802ff0b14b3573aeb8ae1a807a8ba103216` 及其最终报告收口提交 |
| OCI 主仓库与实际运行制品 | `/opt/shoppilot` 保留 V1（`5fbc533`），`/opt/shoppilot-v11-7692aff/repo` 保留原 V1.1.0（`7692aff`），`/opt/shoppilot-v11-137b09e/repo` 运行 Java Backend，`/opt/shoppilot-v11-5a6d480/repo` 运行 Python Agent；六项 Native 服务全部 `active` |
| 正式标签 | 旧 `v0.1.0` 已核对。`v1.0.0` 与 `v1.1.0` 留待负责人审核最终报告后决定是否创建 |
| 数据边界 | MySQL `shop_pilot_v1_release`、Redis DB 14、Qdrant `shoppilot_knowledge_release_v1`、原件 `/var/lib/shoppilot/knowledge-release-v1` |
| 生产配置 | `/etc/shoppilot/shoppilot-release-v1.env` 叠加在 `/etc/shoppilot/shoppilot-native.env` 之后（哈希未变动） |
| 当前 Provider | DeepSeek Chat `deepseek-flash`（`https://api.deepseek.com`，关闭 Thinking），保留千问 `text-embedding-v4` 1024 维独立凭据，Reranker 与混合检索关闭；最终收尾复验实测 Qwen Embedding `1/1`、DeepSeek Chat `2/2`（输入 527 / 输出 62 Token，0 自动重试） |

Batch 01 快速路径、Batch 02 商品与订单只读工具、DeepSeek 与 Catalog 语义修复、V1.1.0 Repair（`137b09e`）及收尾补丁（`5a6d480`：RAG Markdown 空行/CRLF 兼容 + 订单口语路由）均已部署并完成公网闭环验收：双角色登录、Execution 11/13/14/15/18/19/21 的 `tool_names` 及前端展示、A1/A2/A3 真实 DeepSeek 工具调用、R1 原文问答、R2 中文改写（Execution 25 完整召回与核验引用）、R3 无证据拒答及订单口语零付费路由均已通过。Typed v3、多轮历史、混合检索和重排保持关闭。

生产备份完整保留：`/var/backups/shoppilot-release-gate/v1.1.0-pre-20261212T094103Z-7d57eb5c`、`/var/backups/shoppilot-release-gate/v1.1.0-repair-pre-20261212T110431Z`、`/var/backups/shoppilot-release-gate/v1.1.0-py-patch-pre-20261212T114346Z` 及全部 Docker 回滚资产（8 容器 / 9 数据卷）。详情见 [V1.1.0 发布报告](V1_1_0_RELEASE_REPORT.md) 与 [V1.1.0 修复报告](V1_1_0_REPAIR_REPORT.md)。

ShopPilot 现正式进入稳定维护期，不主动进行架构重构或功能扩张。正式版本 Tag、Phase 10 生产启用（`NOT_READY`）与 Phase 11 Stage 3 真实 Qwen 验收（`OPEN`）等待负责人后续独立决策。
