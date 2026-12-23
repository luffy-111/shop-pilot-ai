# Phase 12 交接

2026-12-23 · [统一交接](CURRENT_PROJECT_HANDOFF.md) · [Lite-04B 报告](PHASE12_LITE04B_REPORT.md) · [Lite-04B-R1 报告](PHASE12_LITE04B_R1_REPORT.md) · [Lite-04C-01 报告](PHASE12_LITE04C_01_REPORT.md) · [费用约束及分词复现](PHASE12_COST_SAFETY.md)

- 基线为 [PR #9](https://github.com/luffy-111/shop-pilot-ai/pull/9) 合并后的 `08d492688160f5b8cd59620efa354102883c47dd`。[Offline #26](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51302856566) 仅证明基线。上轮 Lite-04A 文档在本地独立分支 `codex/phase12-lite-04a-audit` 的 `875aa45`，本分支不依赖该文件。
- Lite-04B-R1 交付分支 `fix/phase12-lite-04b-offline-cost-guard`（Draft [PR #10](https://github.com/luffy-111/shop-pilot-ai/pull/10)，最新已验收提交 `70b41fd`）已完成全部审查修复与远端完整 Offline CI（Run #32 [`51326254965`](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51326254965) PASS）。保持 PR #10 为 Draft，不做合并或改动。
- **Lite-04C-01 跨 Worker 模型调用防重与费用预算一致性修复**在独立分支 `fix/phase12-lite-04c-cross-worker-dispatch-guard`（从 `70b41fd` 派生，暂不推送、暂不建 PR）完成实施与验收（见 [Lite-04C-01 报告](PHASE12_LITE04C_01_REPORT.md)）：新增 `V006__add_agent_model_dispatch.sql`、Java `ModelDispatchGuardService`（`agent_execution FOR UPDATE` 行锁 + 三重唯一约束 + Grant 校验）及内部三端点、Python `ModelDispatchClient` 与 `QwenProvider.before_transport` 钩子。已在真实隔离 MySQL 8.0.46（`shop_pilot_lite02_test`）+ Redis 7.0.15（DB 15）+ 双独立 Python Worker OS 进程上通过全部 9 个并发/崩溃/重启/断连/200 次并发/Grant 重放场景，本地完整 Offline 回归全绿（Python 5257 passed / 6 known / 2 observed、TCP 15、Java 2536、前端 12 及构建、Tokenizer 8/8）。等待 ChatGPT 独立审查，未授权前不得推送、建 PR、合并或进入 Lite-04C-02。
- 仅用 MockTransport、FakeProvider、隔离专库 `shop_pilot_lite02_test` 和本地固定样本；真实模型/Embedding/Rerank 出站为 0。原始 [Acceptance 01](PHASE12_LITE_ACCEPTANCE_01_REPORT.md) 的 NOT_PASS 保留。
- 后续进入真实计费验收前仍须逐项解决并单独授权：真实模型版本绑定、输入上限、Demo Embedding 跨进程边界、账单与独立账户硬限额、合成数据范围、调用数、总金额与立即停止条件。未获批准维持真实出站关闭。
- 本轮未改生产 `V005`/`V006`、Demo 账号、前端入口、发布标签 `v1.1.0` 或生产服务。真实索引、RAG、模型账单和发布各自需要授权。
