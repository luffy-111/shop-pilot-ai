# Phase 12 交接

2026-12-23 · [统一交接](CURRENT_PROJECT_HANDOFF.md) · [Lite-04B 报告](PHASE12_LITE04B_REPORT.md) · [费用约束及分词复现](PHASE12_COST_SAFETY.md)

- 基线为 [PR #9](https://github.com/luffy-111/shop-pilot-ai/pull/9) 合并后的 `08d492688160f5b8cd59620efa354102883c47dd`。[Offline #26](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51302856566) 仅证明基线。上轮 Lite-04A 文档在本地独立分支 `codex/phase12-lite-04a-audit` 的 `875aa45`，本分支不依赖该文件。
- 交付分支为 `fix/phase12-lite-04b-offline-cost-guard`。保持 OPEN，等待独立审查。核对 PR 实际 Head、[Actions](https://github.com/luffy-111/shop-pilot-ai/actions/workflows/offline.yml) 的 event 与套件。pull_request 仅跑 Quick 和 Contracts，完整 Offline 需在该分支单独触发 workflow_dispatch。禁止自行合并。
- 仅用 MockTransport、FakeProvider、模拟 JDBC 和本地固定样本。Windows 忽略目录内分词制品需按摘要准备，分词预检独立于 Offline。无需 SSH、数据库或供应商凭据。原始 [Acceptance 01](PHASE12_LITE_ACCEPTANCE_01_REPORT.md) 的 NOT_PASS 保留。
- Lite-04C 前先解决跨进程重放证明、真实模型版本绑定、输入上限、账单及独立账户硬限额。逐项取得模型、地域、独立密钥权限、合成数据范围、调用数、总金额和立即停止条件的明确授权。未获批准维持真实出站关闭。严禁把模拟用量作为真实扣费证据。
- 本轮未改 V005、Demo 账号、前端入口、发布标签或生产服务。真实索引、RAG、模型账单和发布各自需要授权。
