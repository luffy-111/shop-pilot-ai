# Phase 12 Lite-04B-R1 漏洞修复与离线回归报告

2026-12-23 · 角色：Gemini 接手实施 · 验收方：ChatGPT 独立复核 · PR #10 保持 Draft

[统一交接](CURRENT_PROJECT_HANDOFF.md) · [Phase 12 交接](PHASE12_HANDOFF.md) · [Lite-04B 原始报告](PHASE12_LITE04B_REPORT.md) · [费用约束说明](PHASE12_COST_SAFETY.md)

---

## 一、Git 基线核验

接手前逐项核对仓库 `D:\Project\shop-pilot-ai`、本地分支、远端引用与 PR #10，全部与预期基线完全一致，未执行 reset 或 force push，未更改 PR Base：

| 检查项 | 预期值 | 实际核验结果 |
| --- | --- | --- |
| 工作区与暂存区 | 干净 | 干净（无未提交或未跟踪改动） |
| 开发分支 | `fix/phase12-lite-04b-offline-cost-guard` | `fix/phase12-lite-04b-offline-cost-guard` |
| 接手前 HEAD | `491115dbb7574759c8bedbf526a215c5c0982e72` | `491115dbb7574759c8bedbf526a215c5c0982e72` |
| 本地 `main` | `08d492688160f5b8cd59620efa354102883c47dd` | `08d492688160f5b8cd59620efa354102883c47dd` |
| `origin/main` | `08d492688160f5b8cd59620efa354102883c47dd` | `08d492688160f5b8cd59620efa354102883c47dd` |
| 远端开发分支 | `491115dbb7574759c8bedbf526a215c5c0982e72` | `491115dbb7574759c8bedbf526a215c5c0982e72` |
| PR #10 状态 | Draft=true, Merged=false, Mergeable=true, Base=main | `state=open`, `draft=True`, `merged=False`, `mergeable=True`, `base=main (08d4926)`, `head=491115d` |

> 保留说明：旧 HEAD `491115d` 对应的 [Offline Run #28](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51312867466)（Python 5215 / TCP 15 / Java 2532 / Frontend Unit 12 / Build PASS / KNOWN 6 / OBSERVE 2）与 Codex 原始审查结论 `CHANGES_REQUIRED` 均作为历史审计证据保留，不代替 R1 新 HEAD 回归。

---

## 二、Codex 原始问题与 Gemini 独立复现

### P1：Demo Embedding 重复 JSON 字段绕过漏洞

- **Codex 原始问题**：`agent-python/app/knowledge/indexing.py` 对 Embedding 响应调用默认 `json.loads(raw)`，遇到重复 JSON 字段（如 `{"usage":{"total_tokens":8193,"total_tokens":0}}` 或重复 `model`）时 Python 默认解析器只保留最后一个值，导致超限用量被解释为 0 或非法模型身份被覆盖绕过。
- **Gemini 独立复现（修复前，基于 `491115d`）**：
  - 构造原始 UTF-8 字节响应 `{"model":"text-embedding-v4","usage":{"total_tokens":8193,"total_tokens":0},"data":[{"index":0,"embedding":[1.0,0.0,...]}]}` 并经 `httpx.MockTransport` 返回给 `QwenEmbedding.demo_query("退货规则", limits, transport)`。
  - **修复前实测结果**：`ACCEPTED_VECTOR_LEN=1024`, `billing_unknown=False`, `can_chat=True` —— 漏洞确凿复现，异常超限响应被放行并返回了 1024 维向量。

### P2：逻辑调用尝试与 HTTP 传输派发统计差异

- **Codex 原始问题**：在 `agent-python/app/workers/agent_worker.py`、`app/clients/qwen_provider.py` 与 `app/semantics/model_session.py` 中，请求体超过 32768 字节在传输前被拒绝时，MockTransport 实际接收 0 次、Demo HTTP 派发计数为 0，但 Worker 记入 `model_count=1` 且产生 1 条失败 `ModelCallReport`，内部观测对象无法区分「逻辑调用尝试」「HTTP 传输派发尝试」「供应商用量已验证」「已派发但费用未知」。
- **Gemini 独立复现（修复前，基于 `491115d`）**：
  - 以超长问题 `"查销售额 " + "a" * 33000` 经 `AgentWorker` + `SemanticValidator` + Demo `QwenProvider` + `httpx2.MockTransport` 运行。
  - **修复前实测结果**：`code=MODEL_SEMANTIC_FAILED`, `mock_received=0`, `demo_chat_dispatches=0`, `demo_billing_unknown=False`, `worker_model_usage_len=1`, `ModelCallReport(call_seq=1, outcome='FAILED', observation=ModelObservation(model=None, finish_reason=None, usage=Usage(None, None)))` —— 漏洞确凿复现，失败记录中缺失传输派发标记、派发序号与计费审计状态。

---

## 三、实际修复内容

### P1 修复（提交 `83241e0`）

1. **复用统一严格 JSON 对象解析**：抽离 `agent-python/app/core/strict_json.py`（复用 `qwen_provider.py` 既有的 `object_pairs_hook` 与 `parse_constant` 逻辑），`qwen_provider.py` 与 `indexing.py` 共用同一实现，避免重复建设。
2. **Demo Embedding 整树严格解析**：在 `agent-python/app/knowledge/indexing.py` 的 `QwenEmbedding._request()` 中：
   - 保留原始响应字节 `raw_bytes = bytes(raw)`，避免校验前丢失字节信息。
   - 当 `limits is not None`（Demo 路径）时，先按严格 UTF-8 解码 `raw_bytes.decode("utf-8")`（同时拒绝非法 UTF-8 与 UTF-8 BOM），再调用 `parse_strict_json_object()`：
     - 对**完整 JSON 响应树**中所有嵌套 JSON 对象统一拒绝重复字段（不仅限于 `usage.total_tokens`）；
     - 拒绝 `NaN`、`Infinity`、`-Infinity` 等非标准 JSON 数值常量；
     - 拒绝非顶层对象（如数组/标量）。
   - 校验 `data` 元素类型并将 `RecursionError` 纳入异常捕获，统一映射为 `IndexFailure("EMBEDDING_FAILED", 502)`。
   - `finally` 保持保守逻辑：凡失败均调用 `limits.mark_billing_unknown()`、记录 `BILLING_UNKNOWN`，不返还已认领的 Embedding 名额、不返回任何向量，并封锁后续 Chat 与 Embedding 派发。
   - 当 `limits is None`（普通商家路径）时继续使用 `json.loads(raw_bytes)`，保持普通商家原有解析行为与调用合同不变。
3. **只读审计属性**：在 `agent-python/app/schemas.py` 的 `DemoLimits` 新增只读 `@property`（`billing_unknown`、`chat_dispatches`、`embedding_claimed`），不改变 Pydantic 校验与序列化字段。

### P2 修复（提交 `68a56b8`）

1. **内部审计状态与观测扩展（`agent-python/app/clients/qwen_provider.py`）**：
   - 新增内部枚举 `DispatchAuditStatus`（`NOT_DISPATCHED`、`DISPATCHED_USAGE_VERIFIED`、`DISPATCHED_BILLING_UNKNOWN`）。
   - 在 `ModelObservation` 新增默认内部审计字段：`transport_dispatched`、`transport_dispatch_seq`、`usage_verified`、`billing_unknown` 与只读属性 `dispatch_status`。
   - 明确语义边界：`transport_dispatched=True` 仅表示请求通过全部预检并进入 HTTP 传输层尝试，**不代表**供应商已经收到请求，更**不代表**已经发生最终扣款。
   - 在 `_observe_request()` 通过全部预检（含 32768 字节上限与 Demo 额度认领）后才递增 `transport_dispatch_count` 并置 `call.transport_dispatched = True`；超长预检拒绝或配置错误均保持 `transport_dispatched=False`、`transport_dispatch_seq=None`、`billing_unknown=False`。
   - 通过 `_Call.observation(succeeded=...)` 统一产出观测快照：已进入传输层且流正常收尾并校验完整用量为 `DISPATCHED_USAGE_VERIFIED`；已进入传输层但失败、断流（含已收到部分 usage 但缺 `[DONE]`）或缺少完整用量为 `DISPATCHED_BILLING_UNKNOWN`。
2. **会话与 Worker 审计贯通（`agent-python/app/semantics/model_session.py`、`agent-python/app/workers/agent_worker.py`）**：
   - 保留 Worker 保守逻辑预算控制：预检失败**不返还** `model_count`（逻辑调用尝试数）。
   - `SemanticModelReport` 与 `ModelCallReport` 暴露只读内部审计属性（`transport_dispatched`、`transport_dispatch_seq`、`usage_verified`、`billing_unknown`、`dispatch_status`）。
   - 修复 `AgentWorker._complete` 成功路径原先丢弃 `on_observation` 的问题，使成功调用同样完整保留传输派发序号与用量验证标记；失败日志增加 `transport_dispatched`、`transport_dispatch_seq`、`billing_unknown`（无正文/无凭据）。
   - `_Run`、`AgentResult` 与 `AgentWorkerError` 提供只读审计计数对比：`logical_call_attempts`、`transport_dispatch_attempts`、`verified_usage_calls`、`billing_unknown_calls`、`failed_model_records`。
3. **契约不变性**：未修改数据库结构、公开 API 或 SSE 对外协议（`sse_transport.py` 仅投影既有公开字段，内部审计字段不会泄露到 SSE 终帧）。

---

## 四、新增测试清单（共 +33 项）

### P1 新增测试（提交 `4d1f37d`，`agent-python/tests/test_knowledge_retrieval.py`，+23 项）

全部使用原始 HTTP 响应字节（`bytes`）+ `httpx.MockTransport` 构造，未通过 Python 字典构造重复键：

- `test_demo_embedding_rejects_raw_duplicate_and_malformed_json_and_blocks_followup`（21 组参数化）：
  - 重复 `total_tokens`（超限在前/正常在后、正常在前/超限在后、双正常值）
  - 重复 `usage`（超限在前/正常在后、正常在前/超限在后）
  - 重复 `model`（非法在前/合法在后、合法在前/非法在后）
  - 重复 `data`（空在前/合法在后、合法在前/空在后）
  - 重复向量 `index`（非法在前/0 在后、0 在前/非法在后、双 0）
  - 深层嵌套对象重复键（`"usage":{"total_tokens":12,"meta":{"k":1,"k":2}}`）
  - 非标准 JSON 数值（`NaN`、`Infinity`、向量内 `-Infinity`）
  - 非法 JSON（截断、尾部垃圾、顶层数组、非法 UTF-8、UTF-8 BOM）
  - 每组均断言：`EMBEDDING_FAILED`、Qdrant 查询未触发、`billing_unknown=True`、日志含 `BILLING_UNKNOWN`、`embedding_claimed=True`（未返还）、后续 Chat 经 `QwenProvider` 拒绝且派发为 `0`、后续 Embedding 拒绝且无新增派发。
- `test_demo_embedding_accepts_valid_raw_json_and_allows_followup_chat`（1 项）：合法原始字节响应成功返回命中、不进入 `BILLING_UNKNOWN`、后续 Chat 正常放行、第二次 Embedding 仍被单名额拦截。
- `test_ordinary_embedding_contract_unchanged`（1 项）：普通商家 `QwenEmbedding.embed()` 原有调用合同不变。

验证断言证明：

```text
DUPLICATE_JSON_FIELD = REJECTED
BILLING_UNKNOWN = TRUE
EMBEDDING_ALLOWANCE_REFUNDED = FALSE
NEXT_CHAT_DISPATCH = 0
NEXT_EMBEDDING_DISPATCH = 0
```

### P2 新增测试（提交 `6551c4c`，`agent-python/tests/test_demo_cost.py`，+10 项）

- `test_dispatch_audit_distinguishes_logical_attempts_from_http_dispatches`（7 组参数化）：
  - `oversize_preflight`（超长 >32768 字节派发前拒绝：逻辑 1 / 传输 0 / 失败记录 1 / `NOT_DISPATCHED` / `billing_unknown=False`）
  - `provider_config_error`（Provider 配置错误在 `bind_demo` 拒绝：逻辑 0 / 传输 0 / 失败记录 0）
  - `http_503`（逻辑 1 / 传输 1 / 失败记录 1 / `DISPATCHED_BILLING_UNKNOWN`）
  - `read_timeout`（逻辑 1 / 传输 1 / 失败记录 1 / `DISPATCHED_BILLING_UNKNOWN`）
  - `sse_interrupted_before_usage`（逻辑 1 / 传输 1 / 失败记录 1 / `DISPATCHED_BILLING_UNKNOWN`）
  - `sse_interrupted_after_usage`（保留断流前 `prompt_tokens=15`，但因缺 `[DONE]` 仍为 `usage_verified=False`、`DISPATCHED_BILLING_UNKNOWN`）
  - `dispatched_missing_usage`（已派发但缺 Usage：逻辑 1 / 传输 1 / 失败记录 1 / `DISPATCHED_BILLING_UNKNOWN`）
- `test_logical_budget_not_refunded_and_transport_seq_tracks_actual_dispatches`（1 项）：连续 4 次逻辑调用（成功→超长预检拒绝→成功→HTTP 503）后第 5 次触发 `ModelCallBudgetExhausted`；精确比较逻辑尝试数 4、HTTP 传输尝试数 3（序号 1/2/3）、失败记录数 2、用量已验证 2、费用未知 1。
- `test_agent_complete_preserves_audit_and_sse_contract_unchanged`（1 项）：验证 `AgentWorker._complete` 成功路径保留内部审计字段，同时 J01 SSE `done` 终帧 `model_usage` 不包含任何新增内部字段。
- `test_ordinary_provider_tracks_dispatch_and_missing_usage_without_demo_block`（1 项）：验证普通商家合同兼容且缺用量调用内部诚实标为 `DISPATCHED_BILLING_UNKNOWN`。

---

## 五、本地完整离线回归结果

注：本机 Windows 环境安装了 Windows PowerShell 5.1（未安装 PowerShell 7 `pwsh`），因此按 `scripts/check.ps1` 完全一致的隔离环境变量、非回环网络审计钩子与 Maven/npm 离线参数逐套执行，未降低任何断言或扩大豁免范围。

| 回归项 | 命令摘要 | 结果 |
| --- | --- | --- |
| 1. Embedding 定向专项 | `pytest tests/test_knowledge_retrieval.py tests/test_knowledge_answering.py tests/test_knowledge_index.py` | **144 passed** (exit 0) |
| 2. Chat Provider 定向 | `pytest tests/test_qwen_provider.py tests/test_semantic_provider.py` | **138 passed** (exit 0) |
| 3. Demo 费用专项 | `pytest tests/test_demo_cost.py` | **67 passed** (exit 0) |
| 4. Worker & Orchestrator | `pytest tests/test_agent_worker.py tests/test_execution_orchestrator.py` | **165 passed** (exit 0) |
| 5. J01 / P01 / SSE 合同 | `pytest tests/test_j01.py tests/test_p01_client.py tests/test_sse_transport.py tests/test_knowledge_sse_contract.py` | **2777 passed** (exit 0) |
| 6. Python Quick | 7 组专项（含决策回归） | **259 passed, 6 known, 2 observed**（原始 261 passed, 6 xfailed；较旧 HEAD +23）(exit 0) |
| 7. Java Quick | `V11FastPathAndErrorContractTests,AgentExecutionStatusControllerTests` | **36 passed**, 0 failed/error/skipped (exit 0) |
| 8. Contracts | Python 3 组 + Java 2 类 | Python **111 passed** + Java **14 passed** (exit 0) |
| 9. 完整 Offline（Python） | 隔离环境 + 非回环网络审计钩子，`--ignore=tests/test_j01_tcp.py` | **5248 passed, 6 known, 2 observed**（原始 5250 passed, 6 xfailed；较旧 HEAD +33）(exit 0) |
| 9. 完整 Offline（Python TCP） | 隔离环境 + 非回环网络审计钩子，`tests/test_j01_tcp.py` | **15 passed** (exit 0) |
| 9. 完整 Offline（Java） | `mvn -B -ntp -o ... test` | **2532 passed**, 0 failed/error/skipped (exit 0) |
| 10. 前端 Unit & Build | `npm run test:unit` + `npm run build -- --outDir ../runtime-data/local-check/dist` | Unit **12 passed** + Build **PASS** (exit 0) |
| 11. Tokenizer 8/8 预检 | `python -I -B -S scripts/check_lite04b_tokenizer.py` | **8/8 PASS**（6 / 16 / 307 / 50 / 9 / 16 / 4 / 32773）(exit 0) |

- 保留原 6 项 `KNOWN`：`R01-on`、`R03-on`、`R06-on`、`R06-off`、`R09-on`、`R10-on`。
- 保留原 2 项 `OBSERVE`：`K06 (literal=full shop=none)`、`K07 (literal=partial shop=none)`。
- 说明：定向、Quick、Contracts 与 Offline 存在重叠，不重复累加。

---

## 六、Git 提交索引

分支：`fix/phase12-lite-04b-offline-cost-guard`（基于旧 HEAD `491115d`，Base 为 `main` `08d4926`）

1. `83241e0` — `修复(演示)：对 Demo 向量响应实施严格 JSON 解析`
2. `4d1f37d` — `测试(演示)：新增原始字节级重复字段与费用未知专项测试`
3. `68a56b8` — `修复(审计)：区分逻辑调用尝试与 HTTP 传输派发语义`
4. `6551c4c` — `测试(审计)：新增逻辑尝试与传输派发边界测试`
5. `eb7b5ab` — `文档(阶段十二)：补充 Lite-04B-R1 修复与交接报告`（对应远端 `pull_request` Run #29 [`51319738271`](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51319738271) `completed / success`）
6. `dddd060` — `修复(审计)：补齐预算认领后派发前超时与取消的审计记录`（响应 ChatGPT 二轮独立审查反馈）
7. `6a65859` — `文档(阶段十二)：补充 R1 二轮审查边界修复与回归记录`（对应远端 `pull_request` Run #30 [`51323072919`](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51323072919) `completed / success`）
8. `b6ecf84` — `修复(审计)：仅在 Provider 启动后累计语义会话耗时`（响应 ChatGPT 三轮独立审查反馈）
9. 本次文档更新提交（见推送后的最新 HEAD SHA 与最终交付汇总）

---

## 七、二轮独立审查补充修复（预算认领后、派发前边界）

2026-12-23，ChatGPT 对 `eb7b5ab` 完成独立静态审查：P1 严格 JSON 修复静态复核通过；P2 主要实现通过，指出一处未覆盖边界——在 `AgentWorker._complete()` 与 `ProviderSemanticSession.complete()` 中，逻辑预算认领成功之后、进入 `provider.complete()` 之前的第二次 `remaining` 检查若发生超时或取消，已消耗保守逻辑预算但缺少对应的 `NOT_DISPATCHED` 审计记录。

### 补充修复内容（提交 `dddd060`）

1. **`agent-python/app/workers/agent_worker.py` (`AgentWorker._complete`)**：
   - 保持保守预算控制（不返还 `model_count`）。
   - 将第二次 `await state.remaining()` 纳入 `try` 保护，区分 `provider_started`（未进入 Provider 时不虚构 provider 耗时）；无论超时（`AgentWorkerError("EXECUTION_TIMEOUT")` / `TimeoutError`）还是取消（`asyncio.CancelledError`），均写入 `ModelCallReport`（`outcome="FAILED"` 或 `"INTERRUPTED"`，`transport_dispatched=False`、`transport_dispatch_seq=None`、`usage_verified=False`、`billing_unknown=False`、`dispatch_status=NOT_DISPATCHED`），不产生任何 HTTP 请求，也不误标为费用未知。
2. **`agent-python/app/semantics/model_session.py` (`ProviderSemanticSession.complete`)**：
   - 将认领预算后的 `await self._remaining()` 纳入 `try ... finally` 保护；无论超时还是取消，均经 `self._record(SemanticModelReport(...))` 写入对应 `NOT_DISPATCHED` 逻辑调用记录（`billing_unknown=False`），不返还逻辑预算，不发起 HTTP 请求。

### 补充新增测试（+4 项，位于 `agent-python/tests/test_demo_cost.py`，R1 累计 +37 项）

- `test_worker_post_claim_remaining_failure_records_not_dispatched[timeout]`
- `test_worker_post_claim_remaining_failure_records_not_dispatched[cancel]`
- `test_semantic_session_post_claim_remaining_failure_records_not_dispatched[timeout]`
- `test_semantic_session_post_claim_remaining_failure_records_not_dispatched[cancel]`

4 项用例均严格验证：

```text
LOGICAL_CALL_ATTEMPTS = 1
TRANSPORT_DISPATCH_ATTEMPTS = 0
FAILED_MODEL_RECORDS = 1
DISPATCH_STATUS = NOT_DISPATCHED
BILLING_UNKNOWN = FALSE
HTTP_REQUESTS = 0
BUDGET_REFUNDED = FALSE
```

### 二轮完整离线回归结果（基于 `dddd060`）

| 回归套件 | 结果 | 退出码 |
| --- | --- | --- |
| 新增 4 项边界专项（`-k post_claim`） | **4 passed** | 0 |
| 定向套件（`test_demo_cost` + `test_agent_worker` + `test_semantic_provider` + `test_execution_orchestrator`） | **255 passed** | 0 |
| 完整 Offline — Python 全量（隔离环境 + 非回环网络审计钩子） | **5252 passed, 6 known, 2 observed**（原始 5254 passed, 6 xfailed；较旧 HEAD 5215 精确 +37） | 0 |
| 完整 Offline — Python TCP（`test_j01_tcp.py`） | **15 passed** | 0 |
| 完整 Offline — Java 全量 | **2532 passed**, 0 failed/error/skipped | 0 |
| 前端 Unit & Build | Unit **12 passed**；Build **PASS**（7.25s） | 0 |
| Tokenizer 8/8 预检 | **8/8 PASS** | 0 |

- 原有 6 项 `KNOWN` 与 2 项 `OBSERVE` 完整保留，无跳过、无新增豁免。

---

## 八、三轮独立审查补充修复（语义会话 Provider 耗时统计准确性）

2026-12-23，ChatGPT 对 `6a65859` 完成独立审查：P1 严格 JSON 与 P2 派发审计第二轮修复均通过，新发现 `_Run.record_semantic()` 在预算认领后、Provider 启动前发生超时或取消时仍无条件调用 `record_provider_timing()`，导致 `provider_calls_recorded` 递增且 `WorkerTimings.provider_total_ms` 违反「未执行阶段保持 None」的约定。

### 补充修复内容（提交 `b6ecf84`）

1. **`agent-python/app/semantics/model_session.py` (`SemanticModelReport` / `ProviderSemanticSession.complete`)**：
   - 新增内部字段 `provider_started: bool = False`。
   - 预算认领后、`_remaining()` 期间保持 `provider_started = False`；即将进入 `self._provider.complete()` 时置 `provider_started = True` 并记录实际启动时间。
   - `finally` 构造 `SemanticModelReport` 时保留 `provider_started`（未启动时 `elapsed_seconds = 0.0`）。
2. **`agent-python/app/workers/agent_worker.py` (`_Run.record_semantic`)**：
   - 仅当 `report.provider_started` 为 `True` 时调用 `self.record_provider_timing(report.elapsed_seconds, report.observation.first_token_seconds)`；不以 `transport_dispatched` 替代 `provider_started`，确保「已进入 Provider 但在 HTTP 派发前失败」仍准确累计 Provider 执行耗时。

### 补充测试与完整离线回归（基于 `b6ecf84`，R1 累计新增 +39 项）

- 扩充 `test_worker_post_claim_remaining_failure_records_not_dispatched` 与 `test_semantic_session_post_claim_remaining_failure_records_not_dispatched`（4 组参数化）：额外断言 `provider_started is False`、`provider_calls_recorded == 0`、`provider_total_ms is None`。
- 新增 `test_semantic_session_records_provider_timing_when_provider_started_before_http_rejection`：验证超长请求进入 Provider 后在 HTTP 派发前拒绝时 `provider_started=True`、`transport_dispatched=False`、`provider_calls_recorded == 1`、`provider_total_ms is not None`。
- 新增 `test_semantic_session_success_preserves_provider_timing`：验证正常成功调用 `provider_started=True`、`provider_calls_recorded == 1`、`provider_total_ms >= 0`、`provider_first_token_ms >= 0`。
- **完整 Offline 回归（`b6ecf84`）**：
  - 新增/更新耗时边界专项（6 项）：**6 passed** (exit 0)
  - 定向回归（`test_demo_cost` + `test_agent_worker` + `test_semantic_provider` + `test_execution_orchestrator`）：**257 passed** (exit 0)
  - Python 全量（隔离环境 + 非回环网络审计钩子）：**5254 passed, 6 known, 2 observed**（原始 5256 passed, 6 xfailed；较旧基线 5215 精确 +39）(exit 0)
  - Python TCP：**15 passed** (exit 0)
  - Java 全量：**2532 passed**, 0 failed/error/skipped (exit 0)
  - 前端 Unit & Build：Unit **12 passed**；Build **PASS**（6.75s）(exit 0)
  - Tokenizer 8/8：**8/8 PASS** (exit 0)

---

## 九、尚未解决的风险与下一阶段交接要求

1. **真实计费与出站尚未验收**：本轮全程离线，未调用真实 DeepSeek Chat / Qwen Embedding / Rerank，不得将模拟用量或离线测试结论视为生产费用安全已通过。
2. **既有架构边界保持不变**：
   - 跨进程重放防护、持久化逐次未知费用对账、供应商后台隐式模型版本切换、800 码点到 Qwen 8192 Token 的真实输入硬上界、真实完整模板计数与供应商账户硬限额，均须在进入 Lite-04C 之前由负责人单独评审并逐项授权。
   - HTTP 传输派发尝试（`transport_dispatched=True`）仅代表客户端进入传输层，不等同于供应商已接收或已发生最终扣款。
3. **远端完整 Offline CI 核验**：推送后 PR #10 自动触发 `pull_request`（Quick + Contracts）；本机未配置 `gh` CLI 触发 `workflow_dispatch`，若无法通过现有授权自动触发远端完整 Offline，须由人工或具授权环境对最新 HEAD 手动触发并核对结果。
4. **PR 与发布纪律**：PR #10 保持 **Draft**、不合并、不部署、不开放真实供应商出站；由 ChatGPT 完成独立复核后决定是否建议重新独立审查或授权下一阶段。
