# Phase 12 交接

## 2026-12-24 · Phase 12 Lite-05C-00（CI 稳定性与遗留 P2 收口，待审查）

[统一交接](CURRENT_PROJECT_HANDOFF.md) · [Lite-04B 报告](PHASE12_LITE04B_REPORT.md) · [Lite-04B-R1 报告](PHASE12_LITE04B_R1_REPORT.md) · [Lite-04C-01 报告](PHASE12_LITE04C_01_REPORT.md) · [访客隐私与体验报告](PHASE12_LITE05B_REPORT.md) · [Gemini 原始就绪审计](PHASE12_LITE05A_DEMO_READINESS_AUDIT.md) · [费用约束及分词复现](PHASE12_COST_SAFETY.md)

- **基线与 Run #46 原始失败保留**：[PR #10](https://github.com/luffy-111/shop-pilot-ai/pull/10)（`b36ec86`）、[PR #11](https://github.com/luffy-111/shop-pilot-ai/pull/11)（`f6117ec`）、[PR #12](https://github.com/luffy-111/shop-pilot-ai/pull/12)（`c4b4ded`）已合入 `main`。`c4b4ded` 手动 [Offline #47](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51547294583) 通过，但自动推送 [Run #46](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51547234342)（Job `159310270936`）在 `test_agent_worker.py:479` 失败。根因已定位为测试时钟隔离缺陷：Windows `GetTickCount64() / 1000.0` 在冷启动 VM 跨 `2^k` 指数边界时 `(started + 59.5) - started` 约 24.8% 向下舍入 1 ULP（如 `59.499999999999986 < 59.5`），生产代码无预算计算缺陷。
- **本阶段独立分支 `fix/phase12-lite-05c-00-stability`（Draft PR，待审查，未 CLOSED）**：
  - `70e7b68`（任务 A）：测试任务时钟冻结锚点对齐为精确二进制整数秒 `float(math.ceil(real_time()))`，保留 5 秒真实看门狗与恢复校验，新增 10 项跨指数边界回归用例，30 轮独立重复运行 0 失败。
  - `5c905b2`（任务 B，P2-1）：`AgentWorker` 默认强制 Demo 路径具备完整 `ModelDispatchGuard`，缺失/残缺/拒绝/异常均 fail-closed 且断言 0 Provider 出站；正常商家与合法本地 Mock 无回归，新增 12 项测试。
  - `f477d6b`（任务 C，P2-2）：`ConversationService.listVisitor` 空集短路返回 `total="0"`，非空查询统一使用只读 `REPEATABLE_READ` 事务与 5 秒预算，仅基础设施故障映射 HTTP 503 `DATA_SERVICE_UNAVAILABLE`，不吞认证/权限/参数/编程异常，新增 8 项测试。
- **本地验收统计与远端历史记录**：Quick（Python 259 / Java 36 / Frontend Unit 12）PASS；Contracts（Python 111 / Java 14）PASS；完整 Offline（Python **5279 passed / 6 KNOWN / 2 OBSERVE**、Python TCP **15 passed**、Java **2553 passed**、Frontend Unit **12 passed**、Frontend Build **PASS**）退出码 0。远端历史失败保留：Draft PR #13 初版 HEAD `05fb612` 的 [Run #48](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51553339277) PASS，[Run #49](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51553456990) 因新增回归用例看门狗时钟域早于 `shifted_uptime` 登记导致 4 项失败（原目标用例通过），修复后在最新 HEAD 上完成两次独立完整 Offline 验收。
- **剩余生产开放阻塞项与 Lite-05C 准入**：Embedding 跨进程持久化防重、真实 DeepSeek Chat / Qwen Embedding / Rerank 计费与出站、6 篇合成文档真实索引、生产 `V005`/`V006` 迁移、建号、部署和公网入口均未验收且未授权。待 ChatGPT 审查本阶段 Draft PR 并授权合入 `main` 后，准入下一阶段 **Lite-05C**。

## 阶段历史与验收记录

- 基线为 [PR #9](https://github.com/luffy-111/shop-pilot-ai/pull/9) 合并后的 `08d492688160f5b8cd59620efa354102883c47dd`。[Offline #26](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51302856566) 仅证明基线。上轮 Lite-04A 文档在本地独立分支 `codex/phase12-lite-04a-audit` 的 `875aa45`，本分支不依赖该文件。
- Lite-04B-R1 交付分支 `fix/phase12-lite-04b-offline-cost-guard`（Draft [PR #10](https://github.com/luffy-111/shop-pilot-ai/pull/10)，最新已验收提交 `70b41fd`）已完成全部审查修复与远端完整 Offline CI（Run #32 [`51326254965`](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51326254965) PASS）。保持 PR #10 为 Draft，不做合并或改动。
- **Lite-04C-01 跨 Worker 模型调用防重与费用预算一致性修复**在独立分支 `fix/phase12-lite-04c-cross-worker-dispatch-guard`（从 `70b41fd` 派生，暂不推送、暂不建 PR）完成实施与验收（见 [Lite-04C-01 报告](PHASE12_LITE04C_01_REPORT.md)）：新增 `V006__add_agent_model_dispatch.sql`、Java `ModelDispatchGuardService`（`agent_execution FOR UPDATE` 行锁 + 三重唯一约束 + Grant 校验）及内部三端点、Python `ModelDispatchClient` 与 `QwenProvider.before_transport` 钩子。已在真实隔离 MySQL 8.0.46（`shop_pilot_lite02_test`）+ Redis 7.0.15（DB 15）+ 双独立 Python Worker OS 进程上通过全部 9 个并发/崩溃/重启/断连/200 次并发/Grant 重放场景，本地完整 Offline 回归全绿（Python 5257 passed / 6 known / 2 observed、TCP 15、Java 2536、前端 12 及构建、Tokenizer 8/8）。等待 ChatGPT 独立审查，未授权前不得推送、建 PR、合并或进入 Lite-04C-02。
- 仅用 MockTransport、FakeProvider、隔离专库 `shop_pilot_lite02_test` 和本地固定样本；真实模型/Embedding/Rerank 出站为 0。原始 [Acceptance 01](PHASE12_LITE_ACCEPTANCE_01_REPORT.md) 的 NOT_PASS 保留。
- 后续进入真实计费验收前仍须逐项解决并单独授权：真实模型版本绑定、输入上限、Demo Embedding 跨进程边界、账单与独立账户硬限额、合成数据范围、调用数、总金额与立即停止条件。未获批准维持真实出站关闭。
- 本轮未改生产 `V005`/`V006`、Demo 账号、前端入口、发布标签 `v1.1.0` 或生产服务。真实索引、RAG、模型账单和发布各自需要授权。
