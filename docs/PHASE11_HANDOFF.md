# Phase 11 开发交接基线

**更新：2026-12-06。Stage 3 仍为 OPEN，Phase 10 生产启用仍为 `NOT_READY`。**
本文是给下一位开发者（含额度恢复后的 Codex）的恢复入口。阅读顺序：

1. `AGENTS.md`（项目约束与冻结规范）
2. [Phase 11 计划](PHASE11_AGENT_PLAN.md) 的 Stage 3 章节（验收口径、请求账本、历史修复）
3. 本文（当前状态、最新根因、未提交工作、下一步）
4. [语义层重新设计提案](PHASE11_SEMANTIC_REDESIGN.md)（未实施，等待批准）
5. [API 第 19.5 节](API.md#195-04-d-stage-3-内部模型候选核验)（内部协议与口径）

## 1. 当前结论

| 项目 | 状态 |
|---|---|
| Stage 3 真实 Qwen 语义验收 | **OPEN** |
| 最新 A 组归档 | `phase11-stage3-A-20261206-001238-807` |
| A1 | Execution/Snapshot `4949`、回执 `967`，原始语义 `MATCH`、业务 `PASS` |
| A2 | Execution/Snapshot `4950`、来源和话题根 `4949`、回执 `968`，原始评分 `CANDIDATE_GROUNDING`，归一化后 `MATCH`、业务 `PASS` |
| A3/A4 | A3 `NOT_RUN / BATCH_REQUEST_CAP`，A4 `NOT_RUN / DEPENDENCY_BLOCKED` |
| 最新 A 组 Provider 请求 | 8 次（A1 4、A2 4、A3/A4 0） |
| 账本 | **59/60，剩余 1** |
| 本轮新增付费调用 | 0 |
| Git | 检查点前基线为 `b37e4aed73c0ebd1b5c24b11df5749b325540516` |
| 模型/预算 | `qwen3.7-plus`、`thinking_budget=96`、`max_completion_tokens=512`，未改 |

`target_met=false`、`raw_target_met=false`、`stage3_ready=false`。不能因为计划正确就关闭
Stage 3；原始语义质量、补全后语义和业务执行仍分别计分。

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
