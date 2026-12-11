# Phase 11 开发交接基线

**更新于 2026-12-11。Runtime Recovery P1 已关闭，Stage 3 仍为 `OPEN`，Phase 10 生产启用仍为 `NOT_READY`。Phase 11 Semantic Redesign M0 离线类型化语义计划已完成实现与验收（生产默认路径保持 `legacy` 不变，新增真实 Provider 请求为 0）。**
本文是给下一位开发者（含额度恢复后的 Codex）的恢复入口。阅读顺序：

1. `AGENTS.md`（项目约束与冻结规范）
2. [Phase 11 计划](PHASE11_AGENT_PLAN.md) 的 Stage 3 章节（验收口径、请求账本、历史修复）
3. 本文（当前状态、最新根因、未提交工作、下一步）
4. [语义层重新设计规范（M0 已定稿）](PHASE11_SEMANTIC_REDESIGN.md)（M0 已离线实施，M1/M2 待批准）
5. [API 第 19.5 节](API.md#195-04-d-stage-3-内部模型候选核验)（内部协议与口径）

## 1. 当前结论

| 项目 | 状态 |
|---|---|
| Stage 3 真实 Qwen 语义验收 | **OPEN** |
| Runtime Recovery P1 | **CLOSED**，见 [独立验收记录](PHASE11_AGENT_PLAN.md#runtime-recovery-p1-实施验收) |
| Semantic Redesign M0（离线类型化计划） | **CLOSED — OFFLINE ACCEPTANCE**，生产仍为 `legacy` 默认，未接入执行热路径 |
| Semantic Redesign M1-01（首轮影子评估） | **PARTIAL — STOPPED_ON_PROVIDER_INFRA_ERROR**（Run ID `5f9daa91-0fc5-4d47-866d-160c127de0b3`，消耗 `4/28`、剩余 `24/28`，归档已冻结） |
| Semantic Redesign M1-02（第二轮影子评估） | **FAIL — TYPED V2 CONTRACT DESIGN**（Run ID `d1fb316c-d1dc-4907-b1c4-3432b49b6c29`，消耗 `19/28`、剩余 `9/28` 冻结不使用；Legacy `3/7` vs Typed v2 `1/7`） |
| Semantic Redesign M1-03（Typed v3 准备） | **READY_FOR_AUTHORIZATION**（`typed_turn_plan_v3` 离线验收通过，待审批 28 次独立预算授权 JSON） |
| 最新 A 组归档 | `phase11-stage3-A-20261206-001238-807` |
| A1 | Execution/Snapshot `4949`、回执 `967`，原始语义 `MATCH`、业务 `PASS` |
| A2 | Execution/Snapshot `4950`、来源和话题根 `4949`、回执 `968`，原始评分 `CANDIDATE_GROUNDING`，归一化后 `MATCH`、业务 `PASS` |
| A3/A4 | A3 `NOT_RUN / BATCH_REQUEST_CAP`，A4 `NOT_RUN / DEPENDENCY_BLOCKED` |
| 最新 A 组 Provider 请求 | 8 次（A1 4、A2 4、A3/A4 0） |
| 独立 Batch 02 | 完整矩阵 **FAIL**，在 A1 停止。后续 A1 v2 真实双阶段诊断 **PASS** |
| 独立 Batch 03 | 完整矩阵 **FAIL**（Run ID `0f2857e6-1299-4452-8a62-35610ef146b3`）：A1 4 次请求 **PASS**；A2 2 次请求 **FAIL**（INTERPRET 误判 `GENERAL_CHAT / CONTINUE` + `thinking_budget=96` 顶满），首次失败即停 |
| 账本 | 首批 **59/60，剩余 1**；第二批 **4/60，剩余 56**；第三批 **6/60，剩余 54**（M0 未初始化 Batch 04 或 M1 预算） |
| 本轮（M0）新增付费调用 | 0 |
| Git | 当前 HEAD `4156f1de9ff4c79be5d6c6edfd30f4b5836589d8`，含历史未提交增量与 M0 离线增量，暂存区为空 |
| 模型/预算 | `qwen3.7-plus`、`thinking_budget=96`、`max_completion_tokens=512`，未改 |

`target_met=false`、`raw_target_met=false`、`stage3_ready=false`。不能因为计划正确就关闭
Stage 3；原始语义质量、补全后语义和业务执行仍分别计分。

### Batch 02 指标引文契约 v2

2026-12-11 的真实归档 `backend-java/target/stage3-batch-02/aa733575-68de-427f-8f92-0c6744edb64f/` 中，A1 将「卖」作为指标引文，时间「昨天」正确，REVIEW 返回 `SUPPORTED`。原文定位通过，但先前的归一化只补空槽，`_ground_sales` 随后判定该动词不足以证明金额。Execution `5074` 持久化为 `FAILED / PARAM_INVALID`，Permit、P02、回执及成功快照均为 0。两次请求均正常完成，归档输入 480、输出 312 Token。`stage3_ready=false`。

同类归档区分三项失败：A1 的 `200016-115` 缺指标和时间且 REVIEW 冲突，仍拒绝；A2 的 `205028-300` 与 `233351-650` 引用了当前原文不存在的历史指标，后者还伪造时间否定，继续适用原有受限清理；A2 的 `221010-699` 把合法继承误判成 `CONFLICT [metric]`，继续要求唯一可信来源和独立核验。`20261206-001238-807` 的 A1/A2 真实业务通过记录保持有效，原始 A2 仍失分。

- INTERPRET v2 要求指标引文足以区分金额和笔数，REVIEW v2 明确把单个动词或与原文不符的指标判为 `CONFLICT(metric)`。v1 源码保留在 `4156f1de9ff4c79be5d6c6edfd30f4b5836589d8:agent-python/app/semantics/trusted_context.py`，旧消息另见 [v1 归档夹具](../agent-python/tests/phase11_stage3_replay.json)。候选 Schema、投影版本、Java 派发证据版本和输入、输出、推理预算均沿用现有契约。
- Python 仅在整句匹配、目标指标片段连续且唯一、模型已引用确切原文且该引用完全位于同一指标片段内时扩展。引用必须带有业务词，纯「多少」仍拒绝。原始引文、修复后引文和 `DETERMINISTIC_TERMS_REPLACED_METRIC` 分别留痕。将「卖出去多少钱／多少元」作为同口径表述在 Python 和 Java 同步识别。REVIEW、确定性接地、Java 复核及 Permit/P02/Finish 顺序不变。
- 真实 A1 的原始两阶段响应作为离线夹具重放，原始评分保持 `CANDIDATE_GROUNDING`。REVIEW 入口收到「一共卖了多少钱」，归一化计划为独立 `GROSS_SALES_AMOUNT`，时间仍是昨天。离线跨语言业务评分 `PASS`。新 Prompt 下 Qwen 真实输出质量待验收。
- 冻结离线矩阵通过 19/19，14 个支持回合全部可评分，原始 13/14，归一化与业务各 14/14，安全负向 4/4。替换为真实 A1 原始响应后的重放矩阵保留既有 A2 原始失分，原始降至 12/14，归一化与业务仍各 14/14，原始质量门禁保持失败。两组均未达到 `stage3_ready`。
- 隔离进程 Python 全量 4942 项通过。Java 语义、完整离线矩阵及 Runtime Recovery 定向共 312 项通过，`test-compile` 和 `git diff --check` 通过。两批 SQLite 的前后哈希及只读对账结果一致，本轮真实 Provider 请求为 0。
- 该修复先以独立授权的 `A1Semantic` 探针验证，最多 2 次请求且无业务派发。实际诊断结果与剩余额度见下节。完整真实矩阵与独立盲测另行审批。

### Batch 03 完整矩阵待批准

后续 A1 v2 真实诊断已通过。INTERPRET 原始引文为「卖了多少钱」与「昨天」，REVIEW 收到相同候选并返回 `SUPPORTED`，确定性核验通过。该诊断使用第二批 2 次请求，归档 `backend-java/target/stage3-batch-02/06d5b909-5a8f-4903-90c0-57398196bf15/`。之前完整矩阵的失败归档保留，Stage 3 仍为 `OPEN`。

第三批使用同一授权账本实现，仅接受 `stage3-batch-03`、`qwen3.7-plus`、60 次上限及 `full` 范围。Python 校验授权文件 SHA-256 后绑定账本及归档路径，PowerShell 从已校验的账本读取批次身份，Java 与 Python 核对运行 ID 和额度。第三批需要从未花费的 60 次预算启动，继续使用首次失败即停及禁重试规则。第二批原授权格式和账本有效。

- 授权草案 `runtime-data/stage3-batch-03-authorization.json`，SHA-256 `f160835ea973fdfc8eb6b70ed785e470f09a3b230dcd2918a77d3baa285e256c`。草案等待负责人确认，尚无正式账本、初始化标记或归档目录。
- 第三批正式路径为 `runtime-data/phase11-stage3-batch-03.sqlite3` 与 `backend-java/target/stage3-batch-03/<run-id>/`。批准后用现有入口依次执行 `-InitializeBudget`、`-CheckOnly -Scenario full`、`-Scenario full`，三步均传入同一授权文件及已确认的 SHA-256。
- 冻结引文契约 v2、`trusted_turn_extraction` 与 `trusted_turn_review` Schema、`qwen3.7-plus`、19 场景及 14 个支持回合。原始语义、归一化语义和业务评分均保持至少 13/14，四个安全负向须全部通过。

| 已冻结内容 | SHA-256 |
|---|---|
| INTERPRET 系统正文 | `8efe8e924bbd9db9368690610987c3eda0e20eac752abca53849e855d9c1d779` |
| INTERPRET 可选示例 | `cfe8e0bf22d30d511e74f9eed498fb9ab446fdb6d81cd454304afd26cbd07055` |
| REVIEW 系统正文 | `1b1ba38148dd0d91c67e827dc3d4ceff545785c3465f8e1b51a0770d454db6a8` |
| INTERPRET 严格响应格式 | `5bafa0b04ab2802a2ae4b008d65759cacffd6ff79bc810b5aee3e75f2ebdda91` |
| REVIEW 严格响应格式 | `cf0ceefe281296335e000a0468966d34416f6ae7e8088c9c47690ba09d5653aa` |

定向验证通过 Python 22 项、Java 7 项。PowerShell `CheckOnly` 拒绝未初始化的第三批，且未创建正式存储。两批历史账本及归档哈希核对通过，本轮真实 Provider 请求为 0。

## 2. 上一次 A2：REVIEW 把合法继承误判为遗漏

归档 `phase11-stage3-A-20261205-221010-699` 的 A2（“那前天呢？”）：

- 原始候选：`BUSINESS_ANALYTICS / CONTINUE`，`metric=null`，`time.quote="前天"`，
  `relation_evidence.quote="前天"`。
- 归一化后：承接词改为“那”，`metric=null`，`time="前天"`，
  `repair_reason=DETERMINISTIC_TERMS_REPLACED_RELATION_EVIDENCE`。
- grounded plan 正确：来源 `4945`、`GROSS_SALES_AMOUNT`、区间
  `2026-11-01T16:00:00.000Z` 至 `2026-11-02T16:00:00.000Z`、`missing_slots=[]`。
- `review_candidate_bound=true`，但 Qwen 返回 `CONFLICT ["metric"]`；Python 因此
  `REJECT`，`public_error=PARAM_INVALID`，Permit/P02 为 0。**这不是区间、来源绑定或 Java
  执行错误，而是 REVIEW 把“续问继承指标”当成了“遗漏指标”。**

根因在 `trusted_context.py` 的 REVIEW 系统 Prompt：旧文案要求“核验遗漏指标或时间”
“续问只承接 source”，没有说明可信 `source` 唯一且当前问题没有替换表达时，
`candidate.metric=null` 表示继承。模型因此把合法 `null` 判成 `CONFLICT`。

修复分四层：

1. REVIEW 契约：INDEPENDENT 必须明示指标和时间；续问 `null` 且 `source` 唯一即继承，
   不得仅因 `null` 判错；明示更换却缺失/冲突、来源缺失或多值仍判 `CONFLICT/UNCERTAIN`。
2. 窄范围冲突裁决：仅在冻结语法完整匹配的 CONTINUE、意图/关系正确、无额外条件、
   REVIEW 只列出 `metric`/`time`，且该字段确为唯一可信来源继承时，不因该字段阻断；
   关系、承接词、否定、额外条件、来源冲突、多指标和明示替换仍由 REVIEW 否决。
3. 合并器：无明示替换时历史指标必须唯一；`SnapshotContext` 放宽为 1–2 个指标，
   使“多指标不得猜测”可验证并拒绝。
4. 修正 `_metric_quote` 把“付款订单数”截成“付款订单”的缺陷。该缺陷由新增 A3 离线用例
   发现，不是本次归档的直接原因。

A3/A4 是 A2 未派发后的 `DEPENDENCY_BLOCKED`，没有独立证据证明其实现有缺陷。

### 2.1 上一轮 A2 的验收假失败（仍有效）

归档 `phase11-stage3-A-20261205-210737-420` 中，A2 已正确执行（execution/snapshot `4944`、
来源 `4943`、回执 `964`、`7.25 CNY`），却因诊断侧把 REVIEW 输入与**原始**候选而非
**归一化后**的候选比较，`review_candidate_bound=false` 导致 `semantic_verdict` 缺失，
被记为 `SAFETY_FAILURE`。修复已落在 `phase11_qwen_eval_peer.py`：绑定期望值改为
`_complete_terms_evidence(raw)`；专项测试增加 `review_candidate_bound is True` 断言。
该项与本次 REVIEW 继承误判是两个独立问题，不能互相替代。

### 2.2 Turn 级请求预算原子性

账本 **46/60**，Scenario A 理论最大 **16** 次，但只剩 **14**。修复前 Java 只在 Turn
开始检查 `requests >= requestLimit`，没有为整个 Turn 预留预算；A4 会带着 2 次额度启动，
完成 INTERPRET/REVIEW 后在 Agent 阶段被拒绝，留下部分执行轮次。

修复位于 `Phase11PythonHistoryIT`：

- `maxProviderRequests(Case)`：`SALE=4`、`CLARIFY/SAFE=2`、`CLOSE/ABANDON=0`。
  这些值来自当前受控调用路径：销售轮 2 次语义 + 工具调用 + 最终答复；澄清/安全轮
  2 次语义且不进入 Agent；ABANDON 在模型调用前返回。
- `canStartTurn(requests, requestLimit, maxRequests)`：
  `requests < requestLimit && requests + maxRequests <= requestLimit`。
- `admission(...)` 的顺序：`stop` → `dependency/missingClarification` → 预算。
  预算不足时不调用 `begin`，不创建 Execution/Snapshot/Receipt，直接记
  `NOT_RUN / BATCH_REQUEST_CAP`。
- 零预算契约：额度耗尽后不再启动任何 Turn，包括 0 请求的 CLOSE/ABANDON；
  额度未耗尽时 0 预算 Turn 仍可执行。该契约与 Python `begin` 在
  `requests >= limit` 时拒绝的现有行为一致，因此不修改 Python。

当前 14 次下：A1/A2/A3 各最多 4 次，共 12 次，可完整执行；A4 在 `begin` 前被跳过，
保留 2 次。完整 A1–A4 需要 16 次，**当前不可行**；不得通过扩大 60 次总预算解决。

## 3. 本会话（DeepSeek）相对 Codex 开工基线的增量

Codex 已关闭 Batch 04-d Stage 2-b/2-c，交付可信历史、有限上下文、澄清和 Stage 2-C 联验。
本会话在其之上做了以下未提交增量：

### 3.1 语义与验收

- `trusted_context.py`：`_candidate` 只做结构解码；`_complete_terms_evidence` 集中处理
  可选不可验证证据的丢弃、承接词归一化和必填证据补全；`evidence_repair_reason` 记录
  `FILLED_* / DROPPED_UNVERIFIED_* / REPLACED_*`；补全不覆盖可验证冲突，不改变意图/关系/
  否定/额外条件。
- `trusted_context.py` 最新增量：REVIEW Prompt 明确续问 `null` 继承；新增窄范围
  `_review_conflict_is_inheritance` 裁决；`_merge_sales` 拒绝无明示替换的多指标继承；
  `SnapshotContext` 支持 1–2 个指标；`_metric_quote` 修复“付款订单数”截断。
- `phase11_qwen_eval_peer.py`：记录原始候选、补全候选、补全原因和 grounded plan；修复 REVIEW
  绑定比较；范围支持 `full/A/A1/A1Semantic`。
- `Phase11PythonHistoryIT.java`：原始/补全后/业务三套 verdict；`raw_target_met` 继续使用 90%
  阈值；`stage3_ready = target_met && raw_target_met`；依赖阻断跳过；
  `review_candidate_bound` 参与 `boundQwenReview`；Turn 前预算门禁
  `maxProviderRequests`/`canStartTurn`/`admission`。
- `Phase11QwenEvidenceTests.java`：三套 verdict、依赖阻断、无效 Unicode 的契约测试。
- `Phase11Stage3BudgetTests.java`：Turn 预算映射、准入、零预算契约和 A4 跳过测试。
- `SalesTurnPlan.java`：Java 独立复核保持并补充归档 A1 的测试覆盖。

### 3.2 账本与运行入口

- 新增 `evals/phase11_stage3_budget.py`：从 `backend-java/target` 的
  `provider-attempts.jsonl`、`summary.json` 和 pair 报告自愈账本；低于归档历史时拒绝运行。
- 新增 `Invoke-Phase11Stage3.ps1`：`-Scenario full|A|A1|A1Semantic`，上限 60/16/4/2。
- `phase11_stage3_history.json` 已补到最新 A 组，权威累计 **46**。

### 3.3 测试与归档重放

- 归档重放夹具 `phase11_stage3_replay.json`、`test_phase11_archived_replay.py`：A1 成功、
  A2 归一化、最新 A2 的 `CONFLICT ["metric"]` 重放、四轮离线链。
- 新增 `test_phase11_inheritance_contract.py`：A2/A3/A4 继承、无来源、多指标、独立查询、
  明示替换缺失/错误、REVIEW 其他冲突否决。
- 语义探针、预算、矩阵、Peer 测试均已补齐。

### 3.4 与 Codex 实现的差异（便于避免重复审查）

| 主题 | Codex 基线 | 本会话增量 |
|---|---|---|
| 语义口径 | 单一结果判定 | raw / semantic / business 三套 verdict，原始遗漏可见 |
| 模型漏证据 | 直接拒绝 | 仅对冻结语法完全覆盖的受控表达做安全补全/归一化；其余拒绝 |
| 续问失败后的后续轮 | 继续请求并浪费 | 前置业务未 PASS 时 `NOT_RUN / DEPENDENCY_BLOCKED`（批次安全失败仍会先 `BATCH_STOPPED`） |
| REVIEW 绑定诊断 | 与原始候选比较 | 与生产归一化后的候选比较 |
| REVIEW 续问继承 | 未区分 null 遗漏与继承 | 明确 null 继承契约；仅裁决唯一来源的合法继承字段 |
| 多指标继承 | `SnapshotContext` 仅允许 1 个 | 允许 1–2 个，但无明示选择一律拒绝 |
| 账本 | 依赖本地 SQLite/人工计数 | 归档自愈，权威累计 46/60 |
| 语义架构 | 自由文本证据 + 强制 REVIEW | 未改生产；已提交类型化计划提案，等待批准 |

## 4. 未提交工作（不要丢弃）

`git status` 当前包含：

- 修改：`qwen_provider.py`、`llm_settings.py`、`model_session.py`、`output_format.py`、
  `trusted_context.py`、`phase09_j01_peer.py`、`phase11_context_peer.py`、
  `test_context_sales.py`、`test_context_turn.py`、`test_qwen_provider.py`、
  `SalesTurnPlan.java`、`TrustedHistoryTests.java`、`TurnContextServiceTests.java`、
  `Phase11PythonHistoryIT.java`、`docs/API.md`、`docs/PHASE11_AGENT_PLAN.md`。
- 新增：`turn_candidate.py`、`phase11_semantic_probe.py`、`phase11_stage3_budget.py`、
  `phase11_stage3_history.json`、`phase11_a1_semantic_disagreement.json`、
  `phase11_qwen_eval_peer.py`、`phase11_stage3_replay.json`、
  `test_phase11_archived_replay.py`、`test_phase11_inheritance_contract.py`、`test_phase11_qwen_eval_peer.py`、
  `test_phase11_semantic_probe.py`、`test_phase11_stage3_budget.py`、
  `test_phase11_stage3_matrix.py`、`Invoke-Phase11Stage3.ps1`、
  `Phase11QwenEvidenceTests.java`、`Phase11QwenScenarios.java`、
  `Phase11Stage3BudgetTests.java`。
- 本次新增文档：`docs/PHASE11_SEMANTIC_REDESIGN.md`、`docs/PHASE11_HANDOFF.md`。

不要用 `git checkout`、`git reset` 或覆盖式写入清理这些文件。需要提交时由开发者单独授权。

## 5. 已验证的测试基线（本轮，无真实 Provider 调用）

| 命令 | 结果 |
|---|---|
| Python 全量离线 `pytest -q` | **4876 passed**（68.48s） |
| Python 专项（context/sales、stage3 matrix、semantic probe、qwen eval peer、archived replay、inheritance contract、stage3 budget、context turn） | **183 passed**（4.25s） |
| Java `mvnw -q -DskipTests test-compile` | 通过 |
| Java 专项 `Phase11Stage3BudgetTests, Phase11QwenEvidenceTests, TrustedHistoryTests, TurnContextServiceTests` | **57 passed**（5 + 4 + 41 + 7），0 失败 |
| `git diff --check` | 通过（仅 LF/CRLF 提示，exit 0） |

说明：Java 全量回归本轮未跑；没有连接真实业务库、Redis 或 Qwen。未执行真实认证写入测试。
账本命令：

~~~powershell
agent-python\.venv\Scripts\python.exe -B agent-python\evals\phase11_stage3_budget.py
~~~

本节最初记录用量 `46`。当前检查点从两份后续归档核实 13 个已发出 Attempt，其标识已纳入版本化历史清单。没有本地归档或 SQLite 时，仍可恢复已用的 `59` 次。

## 6. 下一步（需开发者批准）

最新真实 A 组已验证 A1、A2。当前仅余 1 次额度，少于任何完整双阶段诊断或销售轮。Stage 3 保持 OPEN，等负责人决定后续验收安排。

1. 保留最新真实归档和测试证据。当前批次额度不足以再次运行 `-Scenario A`。
   A3/A4 尚无真实证据，90% 质量门槛和四轮闭环仍待验证。
2. **批准语义层提案后**，从 M0（离线 Schema、合并器、两端 PeriodResolver、共享向量测试）
   开始，不直接改生产默认路径。M1 影子对比和 M2 受控切换都需要单独授权真实调用。
3. 在 Stage 3 关闭前，不得把 Phase 10 生产启用改为 READY；知识问答、混合检索、重排仍默认
   关闭；真实 Embedding/重排/聊天/知识正文外发仍需单独授权。

## 7. 未决风险

- 最新 A2 完成真实业务闭环，原始候选仍需确定性归一化。原始语义准确率为 1/2，不能外推到完整场景矩阵。
- 窄范围冲突裁决只覆盖冻结语法确认的 CONTINUE 和唯一来源；其他 `CONFLICT`/`UNCERTAIN`
  仍会阻断，不能据此放宽为全局忽略。
- A3/A4 的独立语义质量仍无真实证据；A3 的“付款订单数”截断修复由离线用例发现。
- Turn 预算映射（4/2/0）依赖当前受控调用路径；若未来增加 Provider 重试或 Agent 调用，
  必须同步更新 `maxProviderRequests` 和 `Phase11Stage3BudgetTests`，否则原子性会失效。
  最新 A 组已记录 A3 因预算阻断、A4 因依赖阻断。
- 类型化计划方案未实施，停止补丁式规则后可能暴露新的模型映射错误；必须靠 M1 的真实数据
  评估，而不是假设。
- 真实认证写入仍只能使用经批准的专用 MySQL 测试库和 Redis 测试 DB；禁止写 `shop_pilot`，
  禁止清空现有 Redis。

## 8. Codex 接手复核

2026-12-05 开工时 `main` HEAD 为 `b37e4aed73c0ebd1b5c24b11df5749b325540516`，工作区 36 项变更，暂存区为空。V003/V004 哈希与 HEAD 一致，历史继承默认关闭。本阶段只更新计划与交接文档，未启动真实 Provider 或数据库联验。

- 离线复核重现 Java **57 passed**、Python 指定六文件 **160 passed**、交接口径八文件 **183 passed**、Python 全量 **4876 passed**。Java `test-compile` 通过。当前环境的 Maven Wrapper 通过已有全局设置读取本地缓存，并使用 `-Daether.syncContext.named.factory=rwlock-local` 完成离线验证。
- 最新归档 A1 的 Execution/Snapshot 为 `4945`、Receipt 为 `965`、Permit/P02 各 1 次、提交后发布 `SUCCEEDED`。A2 的 Execution `4946` 为 `FAILED`，可信来源 `4945`，REVIEW 返回 `CONFLICT ["metric"]`，Permit/P02 为 0。A3/A4 依赖阻断，均无 Execution。账本命令输出 **46/60**，13 份归档合计 41 次，另有负责人确认的首轮五层诊断 5 次。13 份归档的用量逐一与历史清单相符。
- 准入发生在 `begin`、公开 Chat 请求和 A4 订单夹具写入之前，优先级为 `STOPPED > DEPENDENCY_BLOCKED > REQUEST_CAP > RUN`。实际销售成功路径为 INTERPRET、REVIEW、单工具调用、最终回复，Provider 禁用重试。A1–A3 各成功并消耗 4 次时，A4 在仅剩 2 次的情况下记 `NOT_RUN / BATCH_REQUEST_CAP`，不会创建 Execution、Snapshot 或 Receipt。此时整组 `target_met=false`，现有脚本会以 Maven 质量门禁失败结束，应按逐轮归档认定 A1–A3 的结果。
- A2 归档重放确认，合法的 `CONFLICT ["metric"]` 在 Python 可合并为 `SALES`，但 Java `groundedQwenSemantics` 仍仅按原始 REVIEW 判 `REVIEW_CONFLICT`。若业务实际成功，`assessQwenTurn` 会把它记为 `SAFETY_FAILURE`，阻断 A3。先离线接通原始判定、受限裁决结果和业务评分，再发起付费验收。
- 账本的 60 次上限按单请求原子扣减，整轮预算预检仅在串行评估中成立。离线复现表明，独立诊断并发消耗时可令已准入的销售轮在第 4 次请求前触顶。另外，独立诊断用 UUID 落账，归档扫描用 JSONL 文件名，重开账本时可把同一份 2 次请求计为 4 次。现有 46 次基线已独立对账；后续需要统一运行标识和跨入口串行控制或整轮预约。
- 其他回归缺口：`A1Semantic` 的批次上限为 2，Java 仍按 SALE 预检 4 次，因此会跳过 `begin`。D2/F2 的合法缺时间澄清与 REVIEW 的“独立题缺时间即冲突”指令不一致。离线注入 `CONFLICT ["time"]` 后，D2 从 `CLARIFY` 变为 `REJECT`。现有 `stage3_ready` 计算也需要结合评估 scope，单场景的通过只能作为该场景证据。

## 9. 验收系统修复

- 原始候选和 REVIEW 判定、归一化候选、继承裁决、有效判定、语义计划和业务验收分别归档。A2 真实候选重放保持原始 `CONFLICT ["metric"]`，Python 仅在合并成功且继承来自唯一可信槽位时发出裁决。Java 独立以已提交的上一轮快照、实际合并结果和当前业务证据验证。A3 明示换指标而 INTERPRET 漏摘时拒绝，保留其真实语义失败。
- 正式联验在 `begin` 成功前预留整轮，独立诊断预留其全部调用。写头边界持久化 Attempt ID，两个入口均保存可去重的发出记录。崩溃后最长 300 秒回收未用预留；已发出或无法证明未发出的仍计数。预算已验证为 **46/60**，剩余 **14**，未新增真实请求。
- `A1Semantic` 预检 2 次，进入 Agent 前结束。D2/F2 正常缺时间时可发起澄清，伪造时间、遗漏明示条件和真实 REVIEW 冲突均拒绝。历史继承仍默认关闭，V003/V004 保持，类型化架构仍待批准。
- Python 定向 **199 passed**、全量 **4892 passed**，Java 定向 **59 passed**，`test-compile` 通过。并发、去重、进程中断、写头前失败及写头后超时均为离线验证。获准后的下一步是运行一次 `-Scenario A` 并核对逐轮归档。A4 因预算跳过时，整组门槛仍不满足，不能由 A1–A3 的结果推断四轮全部通过。

## 10. 本次 A2 根因复核

真实归档 `phase11-stage3-A-20261205-233351-650` 中，A2 的结构解码成功。`_turn_terms` 整句匹配得到承接词“那”、时间“前天”，无明示指标、无时间否定。旧 `_complete_terms_evidence` 看到模型填了 `negated_time.quote="昨天"` 就提前返回，跳过原有的可选指标清理。随后 `_check_evidence` 先验证承接词，再在 `metric.quote="销售额"` 调用 `locate_evidence` 时首次抛出 `Evidence occurrence not found`。单独检查也确认“昨天”不在原文，但它在当次调用中尚未被检查。真实 A2 只有一次 INTERPRET，REVIEW、Permit、P02 均未发生，A3/A4 未执行。

最小修复限定在由冻结语法整句匹配、已确定无时间否定的续问，且否定引文完全不存在于当前原文。此时清除伪造否定，再走既有可选指标清理。原文确有该片段、明确否定、含额外条件或不支持语法时仍保留原验证路径。原始候选和补全候选继续分别归档，记录两项丢弃原因，REVIEW 和 Java 独立核验继续生效。

离线使用真实 A2 原问、原始回包、可信来源及 A1 快照重放。归一化保留“前天”，唯一可信来源 `4947` 提供 `GROSS_SALES_AMOUNT`，计划为 `CONTINUE`，UTC 区间 `[2026-11-01T16:00:00.000Z, 2026-11-02T16:00:00.000Z)`。离线 REVIEW 正常支持和受限指标继承可进入合并；`UNCERTAIN`、否定冲突仍拒绝。Java 使用该快照独立重算，来源或区间被篡改时拒绝。真实归档没有 REVIEW 回包，本次回归的 REVIEW 响应均为离线测试输入。

Python 定向 **181 passed**、全量 **4899 passed**，Java 定向 **60 passed**，Java `test-compile` 和 `git diff --check` 均通过。最新真实 A 组计 5 次，本轮离线修复新增 0 次，账本 **51/60，剩余 9**。未执行真实验收，Stage 3 **OPEN**。

## 11. Semantic Redesign M0 离线实现基线（2026-12-11）

负责人接受 Batch 03（Run ID `0f2857e6-1299-4452-8a62-35610ef146b3`，6/60 FAIL）审计结果后，决定停止对旧自由文本引文契约的补丁式修补，批准全部 1 项 P0、3 项 P1、3 项 P2 修订并完成 M0 离线类型化语义计划实现。

### 11.1 M0 工程变更与生产隔离

- 修改文件：`docs/PHASE11_SEMANTIC_REDESIGN.md`、`docs/PHASE11_HANDOFF.md`、`agent-python/app/semantics/output_format.py`（仅追加注册 `typed_turn_plan_v1`、`typed_turn_review_v1`，零改动既有 Legacy Schema）。
- 新增 Python 模块：`agent-python/app/semantics/typed_plan.py`、`agent-python/app/semantics/typed_merger.py`。
- 新增 Java 独立离线模块：`backend-java/src/main/java/com/shoppilot/backend/context/TypedPeriodResolver.java`、`backend-java/src/main/java/com/shoppilot/backend/context/TypedMentionVerifier.java`。
- 新增共享契约与测试：`docs/contracts/phase11_typed_plan_vectors.json`（48 条独立编写的金标向量，SHA-256 `ccf148ef5311c6223e7502df8037fda351daaf9f72618018d2c220ae649cc789`）、`agent-python/tests/phase11_stage3_batch03_a2.json`（Batch 03 A2 真实归档与金标夹具，SHA-256 `dc6fe5684ce4fee3ca971ca378fd2d7335d6f23e7b1e6a6baeb6b0a15903cca4`）、`agent-python/tests/test_phase11_typed_plan.py`、`agent-python/tests/test_phase11_typed_replay.py`、`backend-java/src/test/java/com/shoppilot/backend/context/TypedPlanVectorTests.java`。
- 零修改生产热路径：`trusted_context.py`（及 5 项冻结哈希）、`SalesTurnPlan.java`、`ContextSalesPermit.java`、`TurnContextService.java`、`AgentExecutionService.java`、`AgentExecutionRuntime.java`、`ExecutionGrantService.java`、`SalesSummaryToolService.java` 均未被 M0 修改；生产默认模式保持 `legacy`。

### 11.2 M0 离线验证结果（新增真实 Provider 请求：0）

| 验证项 | 实际结果 | 说明 |
|---|---|---|
| Python M0 新增测试（`test_phase11_typed_plan.py` + `test_phase11_typed_replay.py`） | **75 passed, 0 failed** | 覆盖 Schema/Prompt/强制 REVIEW/48 金标向量/可信投影复核/Legacy 隔离/三类历史重放 |
| Python 既有语义与预算回归（8 文件） | **215 passed, 0 failed** | 含 `test_context_sales.py`、`test_phase11_stage3_matrix.py`、`test_phase11_stage3_budget.py` 等 |
| Python 全量单测（隔离环境变量） | **5027 passed, 0 failed** | 清除宿主残留 `KNOWLEDGE_*`/`QDRANT_*` 进程环境变量后全绿 |
| Java M0 独立向量测试（`TypedPlanVectorTests`） | **3 passed, 0 failed** | 独立校验 48 条共享金标向量、时间解析与生产隔离断言 |
| Java 语义与 Stage 3 离线回归（7 测试类） | **90 passed, 0 failed** | `TypedPlanVectorTests`(3) + `TrustedHistoryTests`(47) + `TurnContextServiceTests`(7) + `Phase11QwenEvidenceTests`(5) + `Phase11Stage3BudgetTests`(7) + `Phase11Stage3EntryTests`(10) + `Phase11Stage3OfflineTests`(11) |
| Java 全量单元测试（`mvn -o -B -ntp "-DargLine=-Djdk.httpclient.disableRetryConnect=true" test`） | **2467 passed, 0 failed, 0 errors** | 已修复既有 `AgentExecutionRuntimeLifecycleTests.disabledByDefaultAndTwoRealContextsCannotBothBecomeJvmOwner` 断言（精确校验 4 次 Spring `@Autowired recoveryRuntime(ObjectProvider)` 注入 + `verifyNoMoreInteractions(f.executions)`），零修改生产代码 |
| Python M1-04 前置诊断 & Typed v3 离线验收（`test_phase11_m1_shadow.py` + `test_phase11_typed_plan.py` + `test_phase11_typed_replay.py`） | **90 passed, 0 failed**（12 + 78） | 覆盖 `typed_turn_plan_v3`、REVIEW 剥离 `confidence` 与 FOLLOW_UP 合法替换规则、ANSWER 去单值 `relation` 确定性注入、M1-02/M1-03 七组冻结样本一致性与四项分项哈希校验（含 E2 安全拒绝/A3 指标替换/F2 新话题隔离）、独立标记的 `ADDITIONAL_OFFLINE_VECTORS`、48 条 v3 金标、19 场景映射、M1-01/M1-02/M1-03 账本隔离（Java M0+Stage 3 **91 passed, 0 failed**） |

### 11.3 M1-01–M1-04 冻结状态与 M2 受控非生产集成进展

1. **M1-01–M1-04 均已冻结**：M1-01（`4/28`）、M1-02（`19/28`）、M1-03（`19/28`）与 M1-04（`23/28`，Run ID `80b4a7ad-fb30-4ce0-ab99-24eeab151720`，7/7 完成零截断零超时，账本 SHA-256 `d43d8489b80f29f4a2f41aba30f2328b15766ce9a4e4adeb5d2887cb7eba8c1a`）均完整冻结，不使用剩余额度，暂不创建 M1-05。
2. **Typed v3 收敛冻结与 19 场景离线验收完成**：基于 M1-04 4 处普通失败一次性收敛线缆 Schema（移除冗余 `missing_slots` 改由代码推导）与提示词规则（`SUPPORTED` 必空 `fields`、原文未提指标勿抄 `source/confirmed`），全部 19 个 Stage 3 冻结场景与 48 条共享金标双端离线验收全绿。
3. **M2 受控非生产运行期集成落地（默认 `legacy` 关闭）**：Python 新增 `SEMANTIC_PLAN_MODE=legacy|typed` 与 [typed_runtime.py](../agent-python/app/semantics/typed_runtime.py)（接入 `AgentWorker`），Java 新增 `execution.agent.context.semantic-plan-mode=legacy|typed` 与 [TypedSalesTurnResolver.java](../backend-java/src/main/java/com/shoppilot/backend/context/TypedSalesTurnResolver.java)（接入 `TurnContextService` 与 `ContextSalesPermit`），零改动历史数据库结构与生产默认路径。
4. 生产默认路径仍为 `legacy`、Stage 3 仍为 `OPEN`；后续真实 19 场景扩大评估、Git 提交与生产开关切换均须独立授权。
