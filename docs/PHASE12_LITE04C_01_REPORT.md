# ShopPilot AI — Phase 12 Lite-04C-01 交付报告

日期：2026-12-23  
分支：`fix/phase12-lite-04c-cross-worker-dispatch-guard`（基于 Lite-04B-R1 已验收基线 `70b41fd59ff0950ba05ff6cdd38fa7946d62a825`）  
定位：跨 Worker 进程模型调用防重与持久化费用预算一致性修复（非生产部署、无真实供应商出站）

---

## 一、Git 基线与依赖关系

| 项目 | 值 | 状态 |
| --- | --- | --- |
| Base `main` | `08d492688160f5b8cd59620efa354102883c47dd` | 未变动 |
| 正式标签 `v1.1.0` | `cd6f2fb55508e955a7dd1260787baf2ac1c7df9b` | 未变动 |
| PR #10 分支 `fix/phase12-lite-04b-offline-cost-guard` | `70b41fd59ff0950ba05ff6cdd38fa7946d62a825`（Draft PR #10） | 未变动 |
| 本轮独立开发分支 | `fix/phase12-lite-04c-cross-worker-dispatch-guard` | 本地提交，暂不推送、暂不建 PR |

**对 PR #10 的依赖关系**：本分支直接从 PR #10 的已验收提交 `70b41fd` 派生，完全复用并延续 Lite-04B-R1 建立的严格 JSON 解析（`strict_json.py`）、`DemoLimits`、以及 `NOT_DISPATCHED` / `DISPATCHED` / `USAGE_VERIFIED` / `BILLING_UNKNOWN` / `provider_started` 审计语义。后续需在 PR #10 经独立审查合入 `main` 后，再基于合入结果评估本分支的衔接与 PR 创建。

---

## 二、第一阶段：跨进程风险审计结论与代码证据

通过对 `agent-python/app/workers/agent_worker.py`、`agent-python/app/semantics/model_session.py`、`agent-python/app/clients/qwen_provider.py`、`agent-python/app/schemas.py` 以及 Java `ExecutionGrantService`、`DemoPolicy`、`ToolReceipt`（`V003`）的静态审计，确认原实现存在跨 Worker 进程预算穿透与重复派发风险：

1. **模型调用次数累计对象**：此前由 Python `_Run.model_count`（`agent_worker.py`）、`DemoLimits._chats_used`（`schemas.py`）和 `QwenProvider._transport_dispatch_count`（`qwen_provider.py`）负责。
2. **内存归属**：上述计数器和 `ExecutionRegistry` **100% 位于单个 Python Worker 进程内存**，无任何跨进程共享存储。
3. **双独立 Worker 并发认领**：若两个独立 Python Worker 进程收到同一个有效的内部请求（携带相同 `execution_id`、`request_id` 与尚未过期的 `ExecutionGrant`），两者各自持有独立的内存计数器，均可各自认领满 `4` 次 Demo Chat 额度（实际派发高达 `2 × 4 = 8` 次）。
4. **Worker 重启后状态丢失**：单个 Worker 崩溃或重启后，进程内存中的 `model_count` 与 `DemoLimits` 归零，无法恢复该 `execution_id` 已经消耗的额度。
5. **HTTP 已派发但响应丢失后的防重**：此前 `billing_unknown` 仅存于进程内 `DemoLimits`；若 Worker A 在 HTTP 已发往供应商后断连/崩溃，Worker B 无法感知存在在途或费用未知的派发，存在再次向供应商发包的风险。
6. **Java Grant、`execution_id` 与内部调用序号的关系**：此前 Java 仅在执行开始时写入 `demo_reservation` 并在 `agent_tool_receipt`（`V003`）对工具调用做幂等约束；模型调用既没有数据库持久化记录，也没有 `(execution_id, call_seq)` 唯一约束，Grant 本身（Redis 210s TTL）在有效期内可被多次携带。

---

## 三、第二阶段：持久化调用防重方案与数据库变化

### 3.1 数据库结构变化（`database/migrations/V006__add_agent_model_dispatch.sql`）

遵循 `AGENTS.md` 第 12 条（Java 独占 MySQL/Redis 写入，Python 仅通过内部受控 API 协作），新增表 `agent_model_dispatch`（仅应用至隔离测试库 `shop_pilot_lite02_test`，**严禁应用至生产库**）：

- 主键：`id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY`
- 核心唯一约束：
  - `uk_agent_model_dispatch_exec_seq (execution_id, call_seq)`：强制同一 `execution_id` 的同一逻辑调用序号全局只能认领一次。
  - `uk_agent_model_dispatch_exec_tseq (execution_id, transport_dispatch_seq)`：强制 HTTP 传输派发序号全局唯一单调。
  - `uk_agent_model_dispatch_exec_token (execution_id, claim_token)`：每次认领绑定随机 32 字节 Hex `claim_token`，防止其他 Worker 伪造推进状态。
- 外键约束：`fk_agent_model_dispatch_execution FOREIGN KEY (execution_id) REFERENCES agent_execution(id)`。
- 状态约束（`CHECK`）：严格保留 Lite-04B 语义，区分：
  - `NOT_DISPATCHED`（逻辑调用已认领，尚未进入 HTTP 传输层，`transport_dispatched = 0`、`transport_dispatch_seq IS NULL`、`usage_verified = 0`、`billing_unknown = 0`）
  - `DISPATCHED`（即将进入或已进入 HTTP 传输层，结果未决，`transport_dispatched = 1`、`transport_dispatch_seq >= 1`）
  - `USAGE_VERIFIED`（已派发且供应商用量已严格核验，`transport_dispatched = 1`、`usage_verified = 1`、`billing_unknown = 0`）
  - `BILLING_UNKNOWN`（已派发但连接中断/协议异常/严格 JSON 失败，费用未知，`transport_dispatched = 1`、`usage_verified = 0`、`billing_unknown = 1`）
- 时间字段均为 `DATETIME(3)` UTC，遵守第一版冻结时间规范。

### 3.2 Java 持久化门禁（MySQL 行锁 + 事务 + Grant 校验）

- `InternalServiceAuthFilter.java`：将 `/internal/v1/agent/model-dispatches/{claim,dispatch,complete}` 纳入双向内部服务密钥认证路径。
- `ExecutionGrantService.java`：新增 `verifyModelDispatch(rawGrant, requestId)`，复用既有 CHAT Grant 的 `"context.read"` 作用域与 Redis 会话/撤销校验。
- `AgentModelDispatchMapper.java` & `ModelDispatchGuardService.java`：
  - 所有状态变更均在 `PROPAGATION_REQUIRES_NEW` + `ISOLATION_REPEATABLE_READ` 事务（默认 5s 超时，可通过 `execution.model-dispatch.tx-timeout-seconds` 在跨跳板集成测试中单独调整）中执行。
  - 按既有锁序先锁定 `conversation` 与 `agent_execution FOR UPDATE`，确保两个独立 Worker 进程在数据库层严格串行竞争。
  - 锁内单次读取该 `execution_id` 全部派发记录（最多 6 行）：
    - 只要存在任意一条 `DISPATCHED` 或 `BILLING_UNKNOWN` 记录，拒绝一切新认领与二次派发（返回 `403 EXECUTION_SCOPE_DENIED`）。
    - 额度上限由 `DemoPolicy.limits`（Demo 商家固定为 `4`）或 `ExecutionConfig.MAX_MODEL_CALLS`（`6`）决定；已认领数达到上限即拒绝（`403 EXECUTION_SCOPE_DENIED`）；重复指定 `call_seq` 触发唯一约束并返回 `409 EXECUTION_ALREADY_EXISTS`。
    - 已认领记录永不删除或返还，Worker 崩溃、超时或取消均保持 `NOT_DISPATCHED` 占位，不返还额度。
    - 事务提交后执行 `recheckGrant`，确保提交瞬间 Grant 未被撤销。
- `InternalModelDispatchController.java`：严格 Jackson `ObjectReader`（启用 `FAIL_ON_READING_DUP_TREE_KEY` 与 `FAIL_ON_UNKNOWN_PROPERTIES`），对外暴露 `/claim`、`/dispatch`、`/complete` 三个内部端点。

### 3.3 Python 客户端与 Worker 集成（零破坏普通商家）

- `agent-python/app/clients/model_dispatch_client.py`：实现 `ModelDispatchGuard` 协议与 `ModelDispatchClient`（复用 `X-Service-Key` + `X-Execution-Grant` + `X-Request-ID`，严格 JSON 解析响应，任何网络异常、超时或协议异常均 `fail-closed`）。
- `agent-python/app/clients/qwen_provider.py`：在 `_observe_request` 中新增可选 `before_transport` 异步钩子，在本地预检（包括 32 KiB 请求体上限）全部通过后、进入 HTTP 传输前向 Java 申请 `DISPATCHED` 租约；使用 `getattr(call, "before_transport", None)` 保证与既有测试桩完全兼容。
- `agent-python/app/semantics/model_session.py`、`agent-python/app/workers/agent_worker.py`、`agent-python/app/main.py`：仅在 `context.demo_limits is not None` 且配置了 `dispatch_guard` 时启用持久化门禁；普通商家无门禁时的原有调用合同、Tool Calling 与 RAG 路径完全不变。

---

## 四、第三阶段：真实隔离 MySQL / Redis + 双独立 Worker 进程并发验收

### 4.1 隔离验收环境

- 目标数据库：`dev-server-osaka` 本机 MySQL 8.0.46 专用测试库 `shop_pilot_lite02_test`（UTC 会话，账号 `lite02_it`，`demo_test_guard` 标记 `lite02_a0375c2_5ac77b`，已单独应用 `V006`）。
- 目标缓存：独立 Redis 7.0.15（端口 `55824`，DB 15，`terminal-it-guard` 标记核验一致）。
- 测试入口：`backend-java/src/test/java/com/shoppilot/demo/CrossWorkerModelDispatchIT.java`（不随默认 `unit` Offline 执行）+ `agent-python/tests/lite04c01_cross_worker_runner.py`（通过 `subprocess.run` 派生真实独立 OS 子进程，无共享内存或进程内锁；供应商侧使用 `httpx2.MockTransport` 精确统计实际 HTTP 命中数）。

### 4.2 九大场景实测结果（全部 PASS）

命令：`mvn -B -ntp -o -Dtest=CrossWorkerModelDispatchIT '-DfailIfNoTests=true' '-DargLine=-Djdk.httpclient.disableRetryConnect=true -Ddemo.test.port=55823 -Ddemo.test.redis=55824' test`

| 场景 | 实测输出与 OS PID 证据 | 实际供应商 HTTP 命中 | MySQL `agent_model_dispatch` 终态核验 | 结果 |
| --- | --- | --- | --- | --- |
| 1. 双 Worker 同时认领同一调用（`call_seq=1`） | `SCENARIO_1_SAME_CALL PASS pids=[4040, 23864] hits=1` | `1` | 1 行：`call_seq=1`, `USAGE_VERIFIED`, `transport_dispatch_seq=1` | **PASS** |
| 2. 双 Worker 同时竞争第 4 次调用额度 | `SCENARIO_2_FOURTH_RACE PASS pids=[14660, 27512] hits=1` | `1`（前 3 次完成 + 第 4 次仅 1 胜出） | 4 行：`call_seq=[1,2,3,4]` 全部 `USAGE_VERIFIED` | **PASS** |
| 3. 双 Worker 竞争第 5 次调用 | `SCENARIO_3_FIFTH_ALL_REJECTED PASS pids=[15240, 25580] hits=0` | `0` | 仍为 4 行，无第 5 行 | **PASS** |
| 4. Worker A 认领后硬崩溃（`os._exit(99)`） | `SCENARIO_4_5_CRASH_NO_REFUND_AND_RESTART_REJECT PASS crash_exit=99 ...` | `0`（未进传输层） | `call_seq=1` 永久保留 `NOT_DISPATCHED`、`transport_dispatched=false`、`billing_unknown=false` | **PASS** |
| 5. Worker B 重启后重复认领 `call_seq=1` 与自动续领 | `... dup_code=EXECUTION_ALREADY_EXISTS next_seq=2` | 重复认领 `0`；自动续领 `1` | 2 行：`call_seq=1 (NOT_DISPATCHED)`, `call_seq=2 (USAGE_VERIFIED)` | **PASS** |
| 6. HTTP 已派发后连接中断崩溃（`os._exit(98)`）不重派 | `SCENARIO_6_INFLIGHT_DROP_NO_REDISPATCH PASS drop_exit=98 worker_b_code=EXECUTION_SCOPE_DENIED worker_b_hits=0` | Worker A `1`，Worker B `0` | 1 行：`call_seq=1`, `DISPATCHED`, `transport_dispatched=true`, `transport_dispatch_seq=1` | **PASS** |
| 7. 双不同 Execution 并发跑满 4 次互不干扰 | `SCENARIO_7_INDEPENDENT_EXECUTIONS PASS pids=[29932, 9320]` | 各 `4`（合计 `8`） | `exec_a` 4 行、`exec_b` 4 行，互不阻塞 | **PASS** |
| 8. 200 次并发重复认领（双独立 OS 进程各 100 次） | `SCENARIO_8A_200_SAME_SEQ_BURST PASS pids=[30300, 18320] ok=[1] rejected=199`<br>`SCENARIO_8B_200_AUTO_SEQ_BURST PASS pids=[27652, 30104] ok=[1, 2, 3, 4] rejected=196` | 无重复成功记录 | `burst_same_seq` 1 行（`call_seq=1`）；`burst_auto_seq` 4 行（`call_seq=[1,2,3,4]`） | **PASS** |
| 9. 已撤销 Grant 重放 | `SCENARIO_9_GRANT_REPLAY_BLOCKED PASS status=403 code=EXECUTION_GRANT_INVALID hits=0` | `0` | 0 行（被授权层直接拦截） | **PASS** |

- JUnit 汇总：`Tests run: 1, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 942.8 s -- in com.shoppilot.demo.CrossWorkerModelDispatchIT`（`BUILD SUCCESS`）。
- 清理与守卫复核：`finally` 块清理了本轮创建的临时执行、派发、会话与预留记录，断言通过 `agent_execution WHERE status='RUNNING' = 0` 且 `demo_reservation` 保持原有 6 笔历史记录未受损。

---

## 五、第四阶段：完整 Offline 工程回归结果

全部 Python 离线套件均在清洗环境变量并加载 `scripts/check.ps1` 同源非回环 `sys.addaudithook` 条件下执行，无任何真实网络出站：

| 检查项 | 实际结果 | 说明 |
| --- | --- | --- |
| 定向 Python（5 文件） | `308 passed` (`3.96s`) | 含新增 `tests/test_model_dispatch_guard.py`（3 项） |
| 定向 Java（4 测试类） | `88 passed` (`4.33s`) | 含新增 `ModelDispatchGuardServiceTests`（4 项） |
| `git diff --check` / `--cached` | `PASS` | 无空白/冲突标记错误 |
| Python Quick（7 文件） | `261 passed, 6 xfailed`（即 `259 passed, 6 known, 2 observed`） | 保留 6 KNOWN + 2 OBSERVE |
| Java Quick（2 测试类） | `36 passed` | PASS |
| Python Contracts（3 文件） | `111 passed` | PASS |
| Java Contracts（2 测试类） | `14 passed` | PASS |
| **Python Full Offline** | **`5259 passed, 6 xfailed`（即 `5257 passed, 6 known, 2 observed`，`95.93s`）** | 较 Lite-04B-R1（`5254`）净增 3 项，6 KNOWN 与 2 OBSERVE 原样保留 |
| **Python TCP** | **`15 passed` (`12.94s`)** | PASS |
| **Java Full Offline** | **`2536 passed, 0 failures, 0 errors, 0 skipped` (`1m40s`)** | 较 Lite-04B-R1（`2532`）净增 4 项；`CrossWorkerModelDispatchIT` 默认排除 |
| **Frontend Unit** | **`12 passed`** | PASS |
| **Frontend Build** | **`PASS` (`vue-tsc` + `vite build`, `4.76s`)** | 输出至 `../runtime-data/local-check/dist` |
| **Tokenizer 8/8** | **`8/8 PASS`** | `single 6`, `history 16`, `tools 307`, `schema 50`, `unicode 9`, `special 16`, `empty 4`, `long 32773` |

---

## 六、七项必备交接说明与未解决风险

1. **实际解决了什么问题**：消除了同一 `execution_id` 在多独立 Python Worker 进程并发或单 Worker 崩溃重启场景下，内存模型调用计数器失真、重复认领同一逻辑调用序号、突破 Demo 4 次调用上限，以及 HTTP 已派发断连后二次发包的风险。
2. **使用了什么持久化机制**：MySQL 8.0.46 持久化表 `agent_model_dispatch`（`V006`）配合 `agent_execution FOR UPDATE` 行锁、`PROPAGATION_REQUIRES_NEW` / `REPEATABLE_READ` 事务、`(execution_id, call_seq)` / `(execution_id, transport_dispatch_seq)` / `(execution_id, claim_token)` 三重唯一约束，以及 Redis `ExecutionGrant` 实时校验。
3. **两个独立 Worker 如何竞争**：每个 Python Worker 进程独立通过 `ModelDispatchClient` 调用 Java 内部端点；Java 在 `agent_execution FOR UPDATE` 行锁下串行化并发请求，胜出者写入 `NOT_DISPATCHED` 记录并获得唯一 `claim_token`，随后在 `before_transport` 阶段升级为 `DISPATCHED` 并获取全局单调 `transport_dispatch_seq`；竞争失败者直接收到 `409 EXECUTION_ALREADY_EXISTS` 或 `403 EXECUTION_SCOPE_DENIED`，不会进入 HTTP 传输层。
4. **哪些场景已通过真实隔离数据库验证**：上述 9 个核心场景全部通过真实独立 OS 进程 + 真实 MySQL 8.0.46（`shop_pilot_lite02_test`）+ 真实 Redis 7.0.15（DB 15）验证。
5. **哪些场景仍未证明（未解决风险）**：
   - 真实公网供应商（DeepSeek Chat / Qwen Embedding / Rerank）的实际网络扣费、真实模型版本绑定与账单对账仍未验证（本轮严格禁止真实出站）。
   - `Demo Embedding` 跨进程并发防重（本轮聚焦 Agent Chat 模型调用 `agent_model_dispatch` 门禁，Demo Embedding 仍依赖既有 `DemoLimits` 与索引流程控制）。
   - 生产库 `shop_pilot_v1_release` 尚未应用 `V005` 与 `V006`，跨 Worker 生产高并发压测与真实多实例部署尚未开展。
   - 跨跳板验收时，为适应 Windows→Tokyo→Osaka SSH 隧道 RTT，场景 8 的 200 次并发在单 Worker 内使用 `Semaphore(8)`（双独立 OS 进程合计 16 并发对齐 Hikari 池）且测试端放宽了交易超时至 20s（生产默认仍严格保持 5s）。
6. **对 PR #10 的依赖关系**：建立在 PR #10（`70b41fd`）之上，未修改 PR #10 分支与 Draft 状态；待 PR #10 审查合并后再决定本分支合入路径。
7. **下一阶段需要什么授权**：需 ChatGPT 独立审查本交付报告及本地提交；后续推送分支、创建 PR、合并代码，以及进入 Lite-04C-02 或任何真实供应商出站/生产迁移，均须分别获得明确授权。

---

## 七、生产环境保护与最终状态

- 生产环境（OCI Osaka 6 项 Native 服务、生产 MySQL `shop_pilot_v1_release`、生产 Redis DB 14、生产 Qdrant、环境变量、Nginx、`v1.1.0` 标签）零变更。
- 真实模型/Embedding/Rerank 网络出站为 `0`。

```text
PHASE12_LITE_04C_01 = READY_FOR_REVIEW
CROSS_WORKER_IDEMPOTENCY = PASS
PERSISTENT_BUDGET_BOUND = PASS
REAL_PROVIDER_CALLS = 0
PRODUCTION_UNCHANGED = PASS
PR_CREATION = NOT_RUN
MERGE = NOT_RUN
DEPLOYMENT = NOT_RUN
```
