# Phase 12 交接

## 2026-12-24 · Lite-05B 本地交付

[访客隐私与体验报告](PHASE12_LITE05B_REPORT.md) · [Gemini 原始就绪审计](PHASE12_LITE05A_DEMO_READINESS_AUDIT.md)

`feat/phase12-lite-05b-demo-experience` 从 `70b41fd` 派生。[完整 Offline #32](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51326254965) 已通过，覆盖的是 PR #10 的 R1 基线。Lite-05B 仅本地验证，未推送。Lite-04C-01（`7493770`）和对应报告保留在原本地分支，未合入。下一步由 ChatGPT 独立审查会话隔离及两条分支的衔接，保留 PR #10 Draft。

访客共用合成业务数据及每日 8 次、500 分额度。对话按 Redis 登录会话隔离，重新登录不继承历史。仅本地 Mock 可以模拟回答，真实出站、生产建号、迁移、索引、部署和公网入口均未授权。下文旧阶段待办以本节为准。

## Lite-04B 历史记录

2026-12-23 · [统一交接](CURRENT_PROJECT_HANDOFF.md) · [Lite-04B 报告](PHASE12_LITE04B_REPORT.md) · [Lite-04B-R1 报告](PHASE12_LITE04B_R1_REPORT.md) · [费用约束及分词复现](PHASE12_COST_SAFETY.md)

- 基线为 [PR #9](https://github.com/luffy-111/shop-pilot-ai/pull/9) 合并后的 `08d492688160f5b8cd59620efa354102883c47dd`。[Offline #26](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51302856566) 仅证明基线。上轮 Lite-04A 文档在本地独立分支 `codex/phase12-lite-04a-audit` 的 `875aa45`，本分支不依赖该文件。
- 交付分支为 `fix/phase12-lite-04b-offline-cost-guard`（Draft [PR #10](https://github.com/luffy-111/shop-pilot-ai/pull/10)）。旧 HEAD `491115d` 经 Codex 独立审查结论为 `CHANGES_REQUIRED`（P1：Demo Embedding 重复 JSON 字段绕过用量/模型校验；P2：超长预检拒绝时逻辑调用数与实际 HTTP 派发数审计语义未区分）。Gemini 已完成 Lite-04B-R1 最小范围修复，并在 ChatGPT 二轮与三轮独立审查后补齐预算认领后派发前超时/取消的 `NOT_DISPATCHED` 审计边界（`dddd060`）以及 `SemanticModelReport.provider_started` 耗时统计准确性（`b6ecf84`，R1 累计新增 39 项离线回归测试，本地完整 Offline Python 5254 passed / 6 known / 2 observed、TCP 15、Java 2532、前端 12 及构建全绿）。保持 PR #10 为 Draft，等待 ChatGPT 最终独立审查并由人工触发最新 HEAD 的远端完整 Offline CI。禁止自行合并或转为 Ready。
- 仅用 MockTransport、FakeProvider、模拟 JDBC 和本地固定样本。Windows 忽略目录内分词制品需按摘要准备，分词预检独立于 Offline。无需 SSH、数据库或供应商凭据。原始 [Acceptance 01](PHASE12_LITE_ACCEPTANCE_01_REPORT.md) 的 NOT_PASS 保留。
- Lite-04C 前先解决跨进程重放证明、真实模型版本绑定、输入上限、账单及独立账户硬限额。逐项取得模型、地域、独立密钥权限、合成数据范围、调用数、总金额和立即停止条件的明确授权。未获批准维持真实出站关闭。严禁把模拟用量作为真实扣费证据。
- 本轮未改 V005、Demo 账号、前端入口、发布标签或生产服务。真实索引、RAG、模型账单和发布各自需要授权。
