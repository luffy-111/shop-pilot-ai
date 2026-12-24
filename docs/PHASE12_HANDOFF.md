# Phase 12 交接

## 2026-12-24 · Phase 12 Lite 正式主干整合（PR #10 + #11 + #12）

[统一交接](CURRENT_PROJECT_HANDOFF.md) · [Lite-04B 报告](PHASE12_LITE04B_REPORT.md) · [Lite-04B-R1 报告](PHASE12_LITE04B_R1_REPORT.md) · [Lite-04C-01 报告](PHASE12_LITE04C_01_REPORT.md) · [访客隐私与体验报告](PHASE12_LITE05B_REPORT.md) · [Gemini 原始就绪审计](PHASE12_LITE05A_DEMO_READINESS_AUDIT.md) · [费用约束及分词复现](PHASE12_COST_SAFETY.md)

- [PR #10](https://github.com/luffy-111/shop-pilot-ai/pull/10)（`70b41fd`，[Offline #32](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51326254965) PASS）已以标准 Merge Commit `b36ec86a7aec70c481d47a87d0f240acaa5fc735` 合入 `main`；[PR #11](https://github.com/luffy-111/shop-pilot-ai/pull/11)（`dc81555`，历史失败 [Run #33](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51531085533) 保留，[Offline #37](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51533105456) PASS）已以标准 Merge Commit `f6117ec8b993d5ef74f39106e6192a08d4e307e9` 合入 `main`；[PR #12](https://github.com/luffy-111/shop-pilot-ai/pull/12)（原 HEAD `fd5752b`，历史失败 [Run #34](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51531124541) / [Run #38](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51533279808) 保留，[Offline #41](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51536724978) PASS）已整合 `main`（`f6117ec`），经统一 Offline 验收后以标准 Merge Commit 合入 `main`。
- 访客共用合成业务数据及每日 8 次、500 分额度，对话按 Redis 登录会话隔离，重新登录不继承历史；跨 Worker 模型调用由 `V006` 持久化门禁防重。仅本地 Mock 可以模拟回答，非 Mock Demo 前端限制不替代服务端出站保护。
- **遗留 P2 与上线边界**：`AgentWorker` 缺少持久化门禁实例时的 fail-closed 防错加固尚待完成；`ConversationService.listVisitor` 事务与 503 异常映射一致性待补齐；Embedding 跨进程持久化防重、真实供应商计费与出站、6 篇合成文档索引、生产 `V005`/`V006` 迁移、建号、部署和公网入口均未验收且未授权。
- 统一 `main` 远端完整 Offline 封版验收后，下一阶段进入 **Lite-05C**（Demo 演示数据与工作台收口）。

## 阶段历史与验收记录

- 基线为 [PR #9](https://github.com/luffy-111/shop-pilot-ai/pull/9) 合并后的 `08d492688160f5b8cd59620efa354102883c47dd`。[Offline #26](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51302856566) 仅证明基线。上轮 Lite-04A 文档在本地独立分支 `codex/phase12-lite-04a-audit` 的 `875aa45`，本分支不依赖该文件。
- Lite-04B-R1 交付分支 `fix/phase12-lite-04b-offline-cost-guard`（Draft [PR #10](https://github.com/luffy-111/shop-pilot-ai/pull/10)，最新已验收提交 `70b41fd`）已完成全部审查修复与远端完整 Offline CI（Run #32 [`51326254965`](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51326254965) PASS）。保持 PR #10 为 Draft，不做合并或改动。
- **Lite-04C-01 跨 Worker 模型调用防重与费用预算一致性修复**在独立分支 `fix/phase12-lite-04c-cross-worker-dispatch-guard`（从 `70b41fd` 派生，暂不推送、暂不建 PR）完成实施与验收（见 [Lite-04C-01 报告](PHASE12_LITE04C_01_REPORT.md)）：新增 `V006__add_agent_model_dispatch.sql`、Java `ModelDispatchGuardService`（`agent_execution FOR UPDATE` 行锁 + 三重唯一约束 + Grant 校验）及内部三端点、Python `ModelDispatchClient` 与 `QwenProvider.before_transport` 钩子。已在真实隔离 MySQL 8.0.46（`shop_pilot_lite02_test`）+ Redis 7.0.15（DB 15）+ 双独立 Python Worker OS 进程上通过全部 9 个并发/崩溃/重启/断连/200 次并发/Grant 重放场景，本地完整 Offline 回归全绿（Python 5257 passed / 6 known / 2 observed、TCP 15、Java 2536、前端 12 及构建、Tokenizer 8/8）。等待 ChatGPT 独立审查，未授权前不得推送、建 PR、合并或进入 Lite-04C-02。
- 仅用 MockTransport、FakeProvider、隔离专库 `shop_pilot_lite02_test` 和本地固定样本；真实模型/Embedding/Rerank 出站为 0。原始 [Acceptance 01](PHASE12_LITE_ACCEPTANCE_01_REPORT.md) 的 NOT_PASS 保留。
- 后续进入真实计费验收前仍须逐项解决并单独授权：真实模型版本绑定、输入上限、Demo Embedding 跨进程边界、账单与独立账户硬限额、合成数据范围、调用数、总金额与立即停止条件。未获批准维持真实出站关闭。
- 本轮未改生产 `V005`/`V006`、Demo 账号、前端入口、发布标签 `v1.1.0` 或生产服务。真实索引、RAG、模型账单和发布各自需要授权。
