# Phase 12 交接

## 2026-12-24 · Phase 12 Lite-05C 已合并并完成验收（`CLOSED`）

[统一交接](CURRENT_PROJECT_HANDOFF.md) · [Lite-05C 报告](PHASE12_LITE05C_REPORT.md) · [Lite-04B 报告](PHASE12_LITE04B_REPORT.md) · [Lite-04B-R1 报告](PHASE12_LITE04B_R1_REPORT.md) · [Lite-04C-01 报告](PHASE12_LITE04C_01_REPORT.md) · [访客隐私与体验报告](PHASE12_LITE05B_REPORT.md) · [Gemini 原始就绪审计](PHASE12_LITE05A_DEMO_READINESS_AUDIT.md) · [费用约束及分词复现](PHASE12_COST_SAFETY.md)

[PR #15](https://github.com/luffy-111/shop-pilot-ai/pull/15) 已通过标准合并提交 [`01cc30be5c8e96153452e8dd2cdfa0634a1d383a`](https://github.com/luffy-111/shop-pilot-ai/commit/01cc30be5c8e96153452e8dd2cdfa0634a1d383a) 集成至 `main`。[main 自动 Offline #60](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51578016735/job/159412776914) 通过，A–D 及 P1-01、P1-02 均已关闭。该 SHA 是代码验收基线，后续交接文档另走 PR。生产仍沿用 `v1.1.0` 发布记录，本轮未部署或连接生产。
- **四项交付完成**：
  - 任务 A（含 PR #15 Review Fix P1-01/P1-02）：`DemoSeed refresh`（默认 `--dry-run`，显式 `--apply`）要求通过独立环境变量 `DEMO_EXPECTED_DATABASE` 显式确认目标库名（不从 JDBC URL 自动提取，干跑与写入均精确比对 `SELECT DATABASE()`），并在 `NOOP_UP_TO_DATE` 提前返回前拦截一切晚于当前可信时钟的未来订单与未来退款事件；按 `Asia/Shanghai` 固定锚点（昨日 23:00 上海 = 昨日 15:00 UTC）原子平移 360 笔订单与 35 笔退款业务时间，保持 `DemoSeed seed` 原幂等行为与普通商家/V005/V006/历史对话/知识文档完全不变；通过一次性 MySQL 8.0.46 `DemoSeedRefreshIT` + `DemoSeedIT`、CLI 校验及 Osaka 专库 `shop_pilot_lite02_test` 实测。
  - 任务 B & D：黑白极简四步可点击体验路径、访客会话隔离隐私文案收口、0 会话空态推荐问法预填、Demo 知识库只读空态提示与普通商家零影响回归（Playwright `114 passed` + 10 张关键视觉截图；明确区分浏览器预填、Mock 回答、真实库统计与未执行的真实 Agent/RAG 验收）。
  - 任务 C：新增只读端点 `GET /api/v1/demo/quota`（`LoginAuthFilter` + `DemoPolicy` 四重绑定保护、只读 `REPEATABLE_READ` 事务、不加写锁/不产生预留/不暴露内部计费或其他访客信息）与前端动态上限快照展示（正常/耗尽/不可用明确区分，无高频轮询）。
- **本地完整 Offline**：Python `5279 passed, 6 known, 2 observed`、Python TCP `15 passed`、Java `2563 passed`、Frontend Unit `15 passed`、Frontend Build `PASS`；真实模型/Embedding/Rerank 调用 `0`，生产环境（`v1.1.0`）未变更。

### Lite-04C-02 技术上下文（仅供方案审查）

下一阶段候选为 Lite-04C-02，等待 ChatGPT 审查 Demo Embedding 跨进程防重与真实出站前置条件。未启动开发，未确定迁移方案或变更费用规则。

- **Chat** 通过 [ModelDispatchClient](../agent-python/app/clients/model_dispatch_client.py) 向 [ModelDispatchGuardService](../backend-java/src/main/java/com/shoppilot/backend/service/ModelDispatchGuardService.java) 认领、确认派发并回报结果。Java 在独立事务内锁定执行并复核 Grant。[V006](../database/migrations/V006__add_agent_model_dispatch.sql) 按执行约束逻辑调用序号、传输序号和认领令牌的唯一性，阶段仅含 `INTERPRET`、`REVIEW`、`AGENT`。在途或计费未知时阻止再次派发。
- **查询 Embedding** 从 [检索入口](../agent-python/app/knowledge/retrieval.py) 调用 [QwenEmbedding.demo_query](../agent-python/app/knowledge/indexing.py)。[DemoLimits.claim_embedding](../agent-python/app/schemas.py) 在同一对象中只允许一次认领，失败不返还。独立进程或重建的对象无法共享该标记，不能据此证明跨进程防重。当前仅允许严格的 `httpx.MockTransport`，[服务入口](../agent-python/app/knowledge/http.py) 未注入该传输，Demo 跳过 Rerank。
- **开放前仍需单独批准** 真实计费验证、六篇合成文档索引、Agent/RAG 联验、生产迁移与发布、Demo 建号及公网入口。沿用[费用安全约束](PHASE12_COST_SAFETY.md)，真实模型调用为 0。

## 2026-12-24 · Phase 12 Lite-05C-00 正式关闭（`CLOSED`）与 Lite-05C 准入（`READY_TO_START`）

[统一交接](CURRENT_PROJECT_HANDOFF.md) · [Lite-04B 报告](PHASE12_LITE04B_REPORT.md) · [Lite-04B-R1 报告](PHASE12_LITE04B_R1_REPORT.md) · [Lite-04C-01 报告](PHASE12_LITE04C_01_REPORT.md) · [访客隐私与体验报告](PHASE12_LITE05B_REPORT.md) · [Gemini 原始就绪审计](PHASE12_LITE05A_DEMO_READINESS_AUDIT.md) · [费用约束及分词复现](PHASE12_COST_SAFETY.md)

- **PR #13 合并与 `main` 自动 Offline 封版**：[PR #13](https://github.com/luffy-111/shop-pilot-ai/pull/13)（HEAD `1a9a766c0a72a3fc6bc9b67dad2618b465901ab1`，远端 [Run #50](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51555223345) PASS、[Run #51](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51555388774) Offline #1 PASS、[Run #52](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51556639916) Offline #2 PASS）已以标准 Merge Commit **`156b13ff6d18402ba4d28c3afc9727cb26717b70`** 合入 `main`（保留开发分支 `fix/phase12-lite-05c-00-stability`）。合入后 `main` 自动 `on: push` 完整 Offline [**Run #53**](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51560558006)（Job [`159354471711`](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51560558006/job/159354471711)，SHA `156b13ff6d18402ba4d28c3afc9727cb26717b70`）**全绿通过（`Offline (exit 0)`，`Offline elapsed: 257.52s`）**：Python **`5279 passed, 6 known, 2 observed`**、Python TCP **`15 passed`**、Java **`2553 passed`**、Frontend Unit **`12 passed`**、Frontend Build **`PASS`**。
- **历史失败记录保留与三项任务全部关闭**：
  - 任务 A（`70e7b68` + `1a9a766`，关闭）：保留 `main` 自动推送 [Run #46](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51547234342)（Job `159310270936`）原始失败及 PR #13 初版 [Run #49](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51553456990)（`05fb612`）新增回归用例看门狗时钟域失败记录。通过 `float(math.ceil(source()))` 精确二进制整数锚点与看门狗同域对齐彻底修复 Lite-Integration-02 遗留 CI 稳定性问题，Run #51/#52/#53 均零复现。
  - 任务 B（`5c905b2`，P2-1 关闭）：`AgentWorker` 默认强制 Demo 路径具备完整 `ModelDispatchGuard`。门禁缺失、残缺、认领不可用及认领未预期异常映射为 `DATA_SERVICE_UNAVAILABLE`；认领阶段授权失效映射为 `EXECUTION_GRANT_INVALID`，额度拒绝映射为 `MODEL_CALL_LIMIT`；部分派发阶段异常使用既有 `MODEL_INVALID_PARAMETERS`；**上述拒绝场景均未产生实际 Provider 出站请求**。`allow_unguarded_demo=True` 仅允许离线测试使用，**禁止生产装配**。
  - 任务 C（`f477d6b`，P2-2 关闭）：`ConversationService.listVisitor` 空集合短路返回 `total="0"`，非空查询统一进入只读 `REPEATABLE_READ` 事务与 5 秒预算，仅基础设施故障映射 HTTP 503 `DATA_SERVICE_UNAVAILABLE`，不吞认证/权限/参数/编程异常。
- **代码基线区分与 Lite-05C 准入**：已通过完整 `on: push` Offline 验收（Run #53）的统一代码基线为 `156b13ff6d18402ba4d28c3afc9727cb26717b70`。**Lite-05C-00 正式关闭（`CLOSED`）**，**Lite-05C 正式开发准入（`READY_TO_START`）**。
- **剩余生产开放阻塞项**：Embedding 跨进程持久化防重、真实 DeepSeek Chat / Qwen Embedding / Rerank 计费与出站、6 篇合成文档真实索引、生产 `V005`/`V006` 迁移、建号、部署和公网入口均未验收且未授权。

## 阶段历史与验收记录

- 基线为 [PR #9](https://github.com/luffy-111/shop-pilot-ai/pull/9) 合并后的 `08d492688160f5b8cd59620efa354102883c47dd`。[Offline #26](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51302856566) 仅证明基线。上轮 Lite-04A 文档在本地独立分支 `codex/phase12-lite-04a-audit` 的 `875aa45`，本分支不依赖该文件。
- Lite-04B-R1 交付分支 `fix/phase12-lite-04b-offline-cost-guard`（Draft [PR #10](https://github.com/luffy-111/shop-pilot-ai/pull/10)，最新已验收提交 `70b41fd`）已完成全部审查修复与远端完整 Offline CI（Run #32 [`51326254965`](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51326254965) PASS）。保持 PR #10 为 Draft，不做合并或改动。
- **Lite-04C-01 跨 Worker 模型调用防重与费用预算一致性修复**在独立分支 `fix/phase12-lite-04c-cross-worker-dispatch-guard`（从 `70b41fd` 派生，暂不推送、暂不建 PR）完成实施与验收（见 [Lite-04C-01 报告](PHASE12_LITE04C_01_REPORT.md)）：新增 `V006__add_agent_model_dispatch.sql`、Java `ModelDispatchGuardService`（`agent_execution FOR UPDATE` 行锁 + 三重唯一约束 + Grant 校验）及内部三端点、Python `ModelDispatchClient` 与 `QwenProvider.before_transport` 钩子。已在真实隔离 MySQL 8.0.46（`shop_pilot_lite02_test`）+ Redis 7.0.15（DB 15）+ 双独立 Python Worker OS 进程上通过全部 9 个并发/崩溃/重启/断连/200 次并发/Grant 重放场景，本地完整 Offline 回归全绿（Python 5257 passed / 6 known / 2 observed、TCP 15、Java 2536、前端 12 及构建、Tokenizer 8/8）。等待 ChatGPT 独立审查，未授权前不得推送、建 PR、合并或进入 Lite-04C-02。
- 仅用 MockTransport、FakeProvider、隔离专库 `shop_pilot_lite02_test` 和本地固定样本；真实模型/Embedding/Rerank 出站为 0。原始 [Acceptance 01](PHASE12_LITE_ACCEPTANCE_01_REPORT.md) 的 NOT_PASS 保留。
- 后续进入真实计费验收前仍须逐项解决并单独授权：真实模型版本绑定、输入上限、Demo Embedding 跨进程边界、账单与独立账户硬限额、合成数据范围、调用数、总金额与立即停止条件。未获批准维持真实出站关闭。
- 本轮未改生产 `V005`/`V006`、Demo 账号、前端入口、发布标签 `v1.1.0` 或生产服务。真实索引、RAG、模型账单和发布各自需要授权。
