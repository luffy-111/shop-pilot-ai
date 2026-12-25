# Phase 12 Lite-04C-02 · Demo 向量查询跨 Worker 派发防重

> 2026-12-25 最终结论 **`CLOSED`**（[PR #17](https://github.com/luffy-111/shop-pilot-ai/pull/17) 已以标准 Merge Commit `f31c28b7a683c931d7c74dc3fb5614b3ef2c1e43` 合入 `main`，`main` 自动 Offline [Run #64](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51728729358) PASS，统一归档见文末）。上轮补验 `BLOCKED` 失败证据与 B-01 修复过程完整保留。

2026-12-24，Windows 本地验收。仅供独立审查，真实供应商验收未授权。

## 基线与范围

- 本地 main、origin/main 均为 `01cc30be5c8e96153452e8dd2cdfa0634a1d383a`。在此创建 `feat/phase12-lite-04c-02-embedding-dispatch-guard`，未引入 PR #16，也未改动其三份文档。
- `a63291893787c74565924453d89ff8604754fcea` 增加 V007、Java 门禁、Mapper、内部请求严格解析和单元测试。
- `b90e8c292ca0b98b086d9917c241b46dc928e27d` 接入 Python 检索路径、模拟传输和跨进程 IT。下列最终测试针对这一代码树。报告单独提交，使用 `git log -1 -- docs/PHASE12_LITE04C_02_REPORT.md` 定位。
- 旧版 DemoLimits 只能约束同一个 P01 对象。重启或复制执行上下文后，本地标记无法证明该执行是否已经发出 Embedding。现在同一执行最多认领一次，崩溃不返还，允许少发。

## 数据库与 Java

[增量迁移 V007](../database/migrations/V007__extend_model_dispatch_for_embedding.sql) 在一条 ALTER 中更新原表 CHECK。V006 的 Git blob 保持 `79a74c9ca8332a27f2abcbd45176699f5c796711`。保留原唯一索引、外键与状态一致性。EMBEDDING 限定 call_seq=0，未派发时 transport_dispatch_seq 为 NULL，派发后为 0。Chat 两种序号仍为 1–6。未增加账本。

[ModelDispatchGuardService](../backend-java/src/main/java/com/shoppilot/backend/service/ModelDispatchGuardService.java) 复用内部授权、独立事务、执行行锁和提交后的 Grant 复核。仅绑定 Demo 且具备有效预留的执行可使用零号。服务和 Mapper 统计 Chat 时排除向量行。任一阶段存在 DISPATCHED 或 BILLING_UNKNOWN 时，阻断新认领及已认领的后续派发。内部控制器拒绝将字符串、小数和布尔值强转成整数，未修改全局 JSON 配置。合法 Chat 接口保持不变。

| 状态 | 进入条件 | 后续行为 |
|---|---|---|
| NOT_DISPATCHED | 认领已提交 | 零号不能重领，未派发不占 Chat |
| DISPATCHED | Java 成功推进状态 | Python 收到匹配回执后才可进入模拟 HTTP。失联时保留阻塞 |
| USAGE_VERIFIED | 完整响应、模型、向量、用量校验通过 | total_tokens 严格整数 0–8192 写入 prompt_tokens，completion_tokens=0。确认成功后才返回向量 |
| BILLING_UNKNOWN | 派发后失败或取消，异常状态写入成功 | 不补零，不重试，阻止后续计费 |

## Python 调用链

[knowledge/http.py](../agent-python/app/knowledge/http.py) 向 DenseKnowledgeRetriever 注入 ModelDispatchClient，服务进程仍设置 demo_transport=None。[QwenEmbedding.demo_query](../agent-python/app/knowledge/indexing.py) 对问题、授权范围、传输类型和门禁做预检，携带 execution_id、requestId 和 Grant 请求 Java。DemoLimits 先同步锁住本地槽位，未授权传输失败也不重用本地槽位，但不会产生数据库认领。每次异步门禁返回后、HTTP 前复核本地期限与费用状态。

只有独立 MockTransport 可进入 Demo 请求，禁用环境代理，无供应商凭据。普通商家 embed() 沿用既有客户端、凭据及返回格式。向量通过校验前不确认用量。传输异常、超时、取消或重复 JSON 键时尝试记录未知。若回写失败则不给出向量，本地关闭后续调用。成功回执丢失时数据库可能已经确认，禁止盲目覆盖终态。

## 隔离数据库和双进程证据

使用 MySQL 官方 Windows 8.0.46 归档，mysqld.exe 的 Oracle America, Inc. 签名有效。下载文件 SHA-256 为 `28E9EDA019D88EFF4478D811EA2110B83F02A3966BE157FE91CC55DEF3AB0D4D`。仅回环随机端口，最终轮 MySQL 58064、UTC +00:00、一次性库 shop_pilot_lite02_test，Redis 8.12.2 端口 58065、独立 DB 15。校验库名、demo_test_guard 与 Redis terminal-it-guard 后运行。未连接大阪或旧虚拟机。

仅在输入流中将 USE 指向一次性测试库，按 V001 至 V006 建表，保留一条已确认的 AGENT(6,6) 记录，再执行 V007。迁移前后索引一致，原用量 (10,4) 保留。接受 EMBEDDING(0,0) 用量 (8192,0)。拒绝两类序号混用、Chat 7、未知阶段、8193、非零输出、已确认却缺少派发号及重复零号。

[CrossWorkerModelDispatchIT](../backend-java/src/test/java/com/shoppilot/demo/CrossWorkerModelDispatchIT.java) 启动真实 Java HTTP，调用[独立进程脚本](../agent-python/tests/lite04c01_cross_worker_runner.py)。执行与 Grant 为隔离夹具，沿用 IT 的 300 秒执行期限，未调整线上 45 秒配置。Python 使用构造的 P01 上下文和真实内部 HTTP，供应商一侧只使用模拟响应。两轮 IT 均通过，第二轮增加明确拒绝码断言，1 个 IT、0 失败、0 错误、0 跳过，49.92 秒。

| 场景 | 进程与模拟请求 | 清理前 MySQL 实测 |
|---|---|---|
| 并发争抢 | PID 3208、6564，合计 1 次 Embedding，随后 4 次 Chat | 零号 USAGE_VERIFIED (8192,0)，另有 1–4 号 Chat，合计 5 行 |
| 认领后退出 | 退出码 99，重启 PID 26392，0 请求，EXECUTION_ALREADY_EXISTS | NOT_DISPATCHED 1 行 |
| 派发提交后、HTTP 前退出 | 退出码 98，重启 PID 5504，0 请求 | DISPATCHED 1 行 |
| 重复 JSON 键 | 1 次模拟请求，重启 PID 21632，0 请求 | BILLING_UNKNOWN 1 行 |
| 成功响应后模拟回写不可用 | 1 次模拟请求，重启 PID 1532，0 请求 | DISPATCHED 1 行 |

后三项重启时均为 EXECUTION_SCOPE_DENIED，后续 Chat 也被拒绝。四个失败场景用量字段均为 NULL。真实 Java HTTP 对 true、0.5、字符串数字和 8193 回写均返回 400，再接受 8192。清理后派发表、执行、预留、会话行数均为 0，Redis DB 15 仅余隔离标记。实例已停止，临时目录和本次下载已清理。

### Lite-04C-01 九项回归

1. 同序号双进程竞争，模拟请求 1 次。
2. 第四次竞争，模拟请求 1 次。
3. 第五次均拒绝，模拟请求 0 次。
4. 认领后退出码 99，名额保留。
5. 重启重领被拒，下一合法序号为 2。
6. 在途退出码 98，后续拒绝且无重派。
7. 两个不同执行各自完成四次。
8. 同号 200 次竞争成功 1 次，自动序号 200 次竞争成功 4 次。
9. 已撤销 Grant 重放返回 403 EXECUTION_GRANT_INVALID，模拟请求 0 次。

## 回归与复核

新增 Java 测试在接入前运行 9 项，1 失败、4 错误，旧门禁不接受 EMBEDDING。实现后 ModelDispatchGuardServiceTests 10、DemoPolicyTests 21、ExecutionGrantServiceTests 47 全通过。Python 定向覆盖知识检索、知识回答、索引、模型派发、向量派发和 Demo 费用，共 248 通过，其中新文件 16 个参数化场景。各套件相互重叠，不相加。

| 本地套件 | 结果 | 耗时 |
|---|---|---|
| Quick | Python 259、Java 36、前端单测 15，差异检查通过 | 41.48 秒 |
| Contracts | Python 111、Java 14 | 25.21 秒 |
| Offline 复验 | Python 5295、TCP 15、Java 2569、前端单测 15，构建通过，退出码 0 | 246.39 秒 |

首轮 Offline 用时 289.55 秒，退出码 1。唯一失败为 `tests/test_phase11_qwen_eval_peer.py:42` 中的 `test_stage3_control_pipe_preserves_original_utf8_under_gbk_locale`，发生在 subprocess.run 调用处。TCP 15、Java 2569、前端单测 15 和构建通过。原脚本未输出完整异常，无法确定是启动、超时还是子进程退出问题。未改动该用例、编码设置、断言或超时。普通定向和按项目隔离参数定向均通过（3.06 秒、3.19 秒）。随后在沙箱外使用原 Offline 脚本复验，通过 PowerShell 断点留存 Python 摘要。两次运行的 Java 阶段没有重叠。首次失败原因仍待复现。

pytest 原始汇总为 5297 passed、6 xfailed。项目脚本从 5297 中单列两个观察用例，正式通过数为 5295。Quick 与 Offline 沿用 6 KNOWN（R01-on、R03-on、R06-off/on、R09-on、R10-on）和 2 OBSERVE（K06、K07）。未改变跳过、断言或基线。工作区、暂存区及相对 main 的 git diff --check 均通过。

### 复验方式

- 在仓库根目录分别执行 `pwsh -NoProfile -File scripts/check.ps1 -Suite Quick`、`-Suite Contracts`、`-Suite Offline`。
- 在 agent-python 中运行 `.\.venv\Scripts\python.exe -B -m pytest -q tests/test_embedding_dispatch_guard.py tests/test_knowledge_retrieval.py tests/test_knowledge_answering.py tests/test_model_dispatch_guard.py tests/test_demo_cost.py tests/test_knowledge_index.py`。
- 在 backend-java 中运行 `mvn.cmd -o "-Dtest=ModelDispatchGuardServiceTests,DemoPolicyTests,ExecutionGrantServiceTests" test`。
- IT 独立于 Offline。仅在授权的一次性本地库上执行 V001–V007，V001 的 USE 在输入流中指向测试库。需有 SHOPPILOT_DEMO 商家和 demo 用户、测试库和 Redis DB 15 的相同随机标记，凭据和标记通过进程变量 LITE_DB、LITE_REDIS、LITE_MARKER 传递。核对本地随机端口后，在 backend-java 运行 `mvn.cmd -o "-Ddemo.test.port=<MySQL端口>" "-Ddemo.test.redis=<Redis端口>" "-Dtest=CrossWorkerModelDispatchIT" test`。不得直接沿用历史默认端口。

## 未覆盖事项和发布边界

- 模拟传输验证了最多一次派发，无法证明供应商接收、扣款或分词精度。800 字符预检和事后 8192 Token 校验不能证明供应商计费硬上界。
- 进程在持久化后崩溃时可能未实际发送。保守保留 DISPATCHED，不自动补发。模拟回写不可用在发送完成请求之前注入，未模拟数据库提交成功后真实断网。
- 未改变单次 29 分预留、每日预算、Chat 四次或工具两次限制。真实 Chat、Embedding、Rerank 共 0 次，未执行真实索引，未动生产、前端、版本标签或公网入口。未推送、建 PR、合并或部署。生产 V007 未执行，后续迁移与真实出站均须另行授权。

## 首轮结论（补验前）

LITE_04C_02 = READY_FOR_REVIEW。V007、JAVA_GUARD、PYTHON_EMBEDDING、CROSS_WORKER_IT、CHAT_REGRESSION、FULL_OFFLINE 均在本地通过。等待独立审查。

## 独立审查后补验 · 2026-12-24

**修复前补验结论为 BLOCKED。** 初审 PASS WITH OBSERVATIONS 后新增 A、B 两组验收。A 通过。B 两个竞争方向均在最后的败方重放断言失败。原验收结果保留供追溯，本节覆盖此前的阶段结论。

- 基线为 `caafacd6b622bb57d768e8bde49d162cdca39d9c`，业务代码仍为 `b90e8c292ca0b98b086d9917c241b46dc928e27d`。测试提交 `1e31c03380f961b24365b162cea998bf43f3bdbd`。
- 仅修改 [CrossWorkerModelDispatchIT](../backend-java/src/test/java/com/shoppilot/demo/CrossWorkerModelDispatchIT.java) 和 [Python 双进程脚本](../agent-python/tests/lite04c01_cross_worker_runner.py)，另更新本报告。独立用例 original、drop、chatFirst、embeddingFirst 分别创建执行，使用真实 Java HTTP、MySQL 和 Redis。IT 共 4 项，2 通过、2 失败、0 错误、0 跳过，67.51 秒，Maven 退出码 1。
- 官方归档哈希与上文一致，Oracle America, Inc. 签名有效。一次性 MySQL 8.0.46 在 127.0.0.1:54632，UTC，Redis 8.12.2 在 127.0.0.1:54633 的 DB 15。V001–V007 通过，原索引和 Chat 行保留。未连接大阪。

### A · 提交后丢弃成功回执 · PASS

执行 16，Worker PID 21652。回环测试代理转发真实内部请求，读取 Java complete 返回的 HTTP 200、execution_id=16、call_seq=0、USAGE_VERIFIED 后，关闭下游连接，向 Worker 返回 0 字节。Python 的模拟 Embedding 命中 1 次，未返回向量，当前上下文标记费用未知。本项没有在 complete 调用前注入异常。

新进程 PID 27116 重领收到 EXECUTION_ALREADY_EXISTS，模拟命中 0 次。PID 13280 正常完成序号 1 的 Chat，模拟命中 1 次。最终 SQL 显示 EMBEDDING(0,0) 仍为 USAGE_VERIFIED，用量 8192/0，AGENT(1,1) 为 USAGE_VERIFIED，用量 15/10。

### B · 跨阶段竞争 · FAIL

先通过真实 Java 门禁认领两条记录。测试连接锁住会话行，依次启动两个独立进程。通过 SHOW FULL PROCESSLIST 观察到两个请求都在等待会话行锁再释放，分别控制两个排队顺序。仅获准方调用一次 MockTransport。胜方用量为本场景独立构造的状态机夹具。重放使用败方原 claim_token，不重新认领，拿到许可后也不再调用模拟供应商。

| 执行 | 首轮获准 PID / 命中 | 首轮 EXECUTION_SCOPE_DENIED PID / 命中 | 完成 PID | 败方重放 PID / 结果 / 命中 |
|---|---|---|---|---|
| 17 | Chat 24016 / 1 | Embedding 26656 / 0 | 9260 | 23592 / DISPATCHED / 0 |
| 18 | Embedding 21912 / 1 | Chat 9036 / 0 | 24644 | 5316 / DISPATCHED / 0 |

下表为从 MySQL 回读的状态，括号中为 transport_dispatch_seq。两组中 Embedding 的 call_seq 均为 0，Chat 均为 1。

| 执行与时点 | Embedding | Chat |
|---|---|---|
| 17、18 初始 | NOT_DISPATCHED (NULL) | NOT_DISPATCHED (NULL) |
| 17 竞争结束 | NOT_DISPATCHED (NULL) | DISPATCHED (1) |
| 17 胜方完成 | NOT_DISPATCHED (NULL) | USAGE_VERIFIED (1) |
| 17 重放后 | **DISPATCHED (0)** | USAGE_VERIFIED (1) |
| 18 竞争结束 | DISPATCHED (0) | NOT_DISPATCHED (NULL) |
| 18 胜方完成 | USAGE_VERIFIED (0) | NOT_DISPATCHED (NULL) |
| 18 重放后 | USAGE_VERIFIED (0) | **DISPATCHED (1)** |

**原因与影响**　ModelDispatchGuardService.java 第 149–177 行验证认领凭据和 NOT_DISPATCHED 状态。存在在途行时第 163 行抛出拒绝异常，没有持久化撤销败方资格。胜方完成后共享阻塞解除，AgentModelDispatchMapper.java 第 145–146 行的更新条件仍匹配原凭据。两次重放均取得首次派发资格，违反补验 B 第 8 项。未观察到同一行重复计费或突破四次 Chat、一次 Embedding 配额。

**待决策**　建议单独审查如何使因竞争被拒的认领永久失效，包括事务提交后再返回拒绝，以及如何区别尚未尝试派发的合法认领。本轮未修改业务实现、V006、V007 或费用规则。两个失败断言保留，不能以默认 Offline 通过替代。

### 回归与证据

- 原 Chat 九项通过。两组 200 次竞争分别获准 1 次和 4 次，撤销 Grant 重放 HTTP 403。
- 原 Embedding 并发 PID 2928、19092，模拟命中 1 次，随后 Chat 4 次。认领后退出、派发后退出、协议异常及回写前故障四次重启均 0 命中。
- Quick 通过，Python 259、Java 36、前端 15。Contracts 通过，Python 111、Java 14。
- 完整 Offline 通过，199.30 秒，退出码 0。Python 5295、6 KNOWN、2 OBSERVE，TCP 15、Java 2569、前端单测 15，前端构建通过。原测试脚本未调整。独立 IT 不属于默认 Offline。
- 本地证据位于 `runtime-data/lite04c02-caafacd/`（Git 忽略）。it1.log 为完整 IT 日志，it1-summary.log 为隔离程序输出，it1-server.log 为实例日志，sql-and-worker-evidence.txt 为 SQL 和进程摘录。Quick、Contracts、Offline 按套件与步骤保留日志。未将环境凭据或运行日志纳入提交。
- 收尾查询显示派发、执行、预留、会话各 0 行，Redis DB 15 只余隔离标记。实例已停止，临时下载及数据已清理。真实供应商调用 0 次，无生产变更。未推送、创建 PR 或合并。

## B-01 修复与复验 · 2026-12-25

本轮从 `516c47872dbc566f0a3b2002b1e0f3acf9453e8c` 继续，保留上节两次重放失败的原始证据。main 仍为 `01cc30be5c8e96153452e8dd2cdfa0634a1d383a`。修改范围限于 V008、Java Mapper 和 Service、测试及本报告。

### 终态和事务

[V008](../database/migrations/V008__add_suppressed_model_dispatch_state.sql) 以一条 ALTER 替换状态与标志 CHECK，保留 V007 的零号、Chat 1–6、用量范围、时间、原索引和外键。SUPPRESSED 表示原认领永久失效，传输、用量确认与费用未知标志均为 0，派发序号和两个 Token 数均为 NULL。CHECK 保证行内一致性。状态转换由 Mapper 条件更新保证，未新增触发器。

- 内部 Controller 验证服务身份与 Grant，Service 在会话和执行行锁内再次复核 Grant。沿用 TransactionTemplate 的 REQUIRES_NEW 和 REPEATABLE_READ，无需依赖 Spring 自调用代理。
- 胜方在同一事务逐行抑制该执行其他 NOT_DISPATCHED 认领，再写入自身 DISPATCHED。条件包含执行、序号、原认领凭据和原状态。任一更新行数异常都会回滚，提交后再次复核授权方可返回许可。
- 针对已有 DISPATCHED 或 BILLING_UNKNOWN 的遗留组合，待派发败方先抑制自己，事务回调正常返回 Optional.empty()。提交后由 Service 抛出 EXECUTION_SCOPE_DENIED，现有 MVC GlobalExceptionHandler 映射 HTTP 拒绝。已抑制行重复请求同样拒绝。Controller 和 Python 客户端无需改变协议。
- 原凭据保留供审计，未删除记录。认领仍按原阶段计数，SUPPRESSED Chat 占用逻辑名额且无传输序号。相同执行和旧序号不能重领，合法的新序号仍能共享同一个执行 requestId。complete 不接受 SUPPRESSED 作为客户端目标，原有完成条件不允许从该终态退出。
- 原崩溃回归在第二次派发前验证 NOT_DISPATCHED，第二次派发后验证旧行 SUPPRESSED。竞争测试在放锁前检查两条初始记录，提交后校验败方终态、凭据不变、标志及空用量。保留原拒绝断言，重放探针若误获许可也会计入 MockTransport。

### 隔离联验

本地测试提交 `237eb0ffc432b82dfbd93cac01c3aba17c79a863`。本轮使用 MySQL 官方 8.0.46 Windows 归档，SHA-256 与首轮一致，Oracle America, Inc. 签名 Valid。仅监听回环，MySQL 51170，Redis 8.12.2 端口 51171、DB 15。执行 V001–V008，对比迁移前后已有行、索引及外键一致。9 次非法更新全部被 CHECK 拒绝，包含虚假零用量、传输号、错误标志、状态和序号不一致。

[隔离 IT](../backend-java/src/test/java/com/shoppilot/demo/CrossWorkerModelDispatchIT.java) 在两个独立 OS Worker 请求均等待同一会话行锁后放行，两种顺序各重复一次。每轮初始均为两行 NOT_DISPATCHED。竞争结束时，胜方 DISPATCHED，败方 SUPPRESSED。胜方完成后使用原 claim_token 重放，再次从 MySQL 回读如下。表中 PID 按胜方、败方、重放进程排列。

| 执行 | 胜方 | PID | MockTransport 命中 | 最终 Chat / Embedding |
|---|---|---|---|---|
| 17 | Chat | 26980 / 14884 / 27512 | 1 / 0 / 0 | USAGE_VERIFIED / SUPPRESSED |
| 18 | Embedding | 26968 / 16948 / 22276 | 1 / 0 / 0 | SUPPRESSED / USAGE_VERIFIED |
| 19 | Chat | 3936 / 22492 / 26092 | 1 / 0 / 0 | USAGE_VERIFIED / SUPPRESSED |
| 20 | Embedding | 22288 / 22420 / 26000 | 1 / 0 / 0 | SUPPRESSED / USAGE_VERIFIED |

四轮首次拒绝、四轮重放均收到 EXECUTION_SCOPE_DENIED。胜方 Chat 的派发序号为 1，Embedding 为 0。败方传输序号、输入及输出用量均为 NULL，原凭据不变。竞争用量由 IT 夹具提供，非供应商账单。

| 场景 | SQL 及进程证据 |
|---|---|
| 胜方完成后败方首次请求 | 21 号 Embedding PID 24464 胜出，Chat PID 25900 拒绝。22 号 Chat PID 9148 胜出，Embedding PID 25280 拒绝。败方在首次请求前已为 SUPPRESSED，均 0 命中 |
| 遗留在途及未知费用 | 23、24 号通过夹具分别保留 DISPATCHED 与 BILLING_UNKNOWN 的 Chat。PID 9404、5620 各收到拒绝，0 命中。HTTP 返回后独立回读 Embedding 均为 SUPPRESSED，证明拒绝没有回滚抑制 |
| 合法顺序请求 | 25 号执行，Chat PID 10548 → 首次 Embedding PID 6516 → Chat PID 25564。依次派发 1、0、2，各命中 1 次，全部 USAGE_VERIFIED |
| 胜方写入失败 | 26 号执行通过夹具令胜方更新违反时间约束，收到 DATA_SERVICE_UNAVAILABLE。两行均回到 NOT_DISPATCHED，传输序号、用量为空 |
| 提交后响应丢失 A | 16 号执行，PID 26144 模拟命中 1，代理收到 HTTP 200 USAGE_VERIFIED，向 Python 返回 0 字节，无向量。PID 13864 重领拒绝且 0 命中，PID 15788 后续 Chat 命中 1 次 |

### 回归结果

- 定向 Java 81 项通过，含门禁 13 项、DemoPolicy 21 项、Grant 47 项。单测验证已抑制行不可重领或完成，抑制 Chat 后只余 3 个名额，4 个认领后第 5 个拒绝。
- MySQL IT 12 项通过，0 失败、0 错误、0 跳过，90.60 秒。原九项 Chat 回归全部通过，同号和自动序号各 200 次竞争获准 1、4 次，撤销 Grant 重放 HTTP 403。原 Embedding PID 25892、24808 仅命中 1 次，随后 Chat 四次。四个故障重启用例均 0 追加请求。
- Quick 通过，Python 259、Java 36、前端单测 15。Contracts 通过，Python 111、Java 14。
- 完整 Offline 通过，163.01 秒，退出码 0。Python 5295、TCP 15、Java 2572、前端单测 15、构建通过。6 KNOWN 与 2 OBSERVE 保持原样。各套件有重叠，不累加。
- 本地日志在 `runtime-data/b01-516c478/`（Git 忽略）。it1.log、it1-summary.log、it1-schema.log 分别记录完整 IT、进程及 SQL 证据、迁移后表结构。targeted.log 和 suites-summary.txt 记录定向测试及三套回归。临时库收尾查询为派发、执行、预留、会话各 0 行，Redis DB 15 仅余隔离标记。进程已停，归档及临时数据已清理。
- 未修改预留算法、费用额度、V006、V007、PR #16、前端或生产配置。真实供应商调用 0 次，无生产操作，未推送、建 PR、合并或发布。未验证实际供应商计费。V008 尚未用于生产，后续部署须单独授权并确保所有派发写入端使用相同状态规则。

**本地结论（合并前）**　B01_SUPPRESSED、V008、CROSS_STAGE_REPLAY、SEQUENTIAL_CALLS、CHAT_REGRESSION、FULL_OFFLINE 均为 PASS。LITE_04C_02 = READY_FOR_REVIEW，等待独立复审。

## 最终集成验收与关闭 · 2026-12-25

ChatGPT 独立源码复审与 GitHub 远端验收结论为全部 `PASS`（V007、V008、B-01 `SUPPRESSED`、双 Worker 持久化防重、事务回滚、成功提交后响应丢失、合法顺序调用、Run #62 Quick + Contracts、Run #63 完整 Offline 及 PR #17 合并准入均 `PASS`）。项目负责人确认授权后，由 Gemini 接手完成最终集成、主干自动 Offline 验收与统一归档：

### 1. PR #17 合并与代码基线一致性

- **合并提交**：[PR #17](https://github.com/luffy-111/shop-pilot-ai/pull/17) 以标准 Merge Commit [`f31c28b7a683c931d7c74dc3fb5614b3ef2c1e43`](https://github.com/luffy-111/shop-pilot-ai/commit/f31c28b7a683c931d7c74dc3fb5614b3ef2c1e43) 合入 `main`（合并时锁定已审查 HEAD）。
- **双父提交与树哈希**：
  - 第一父提交（原 `main`）：`01cc30be5c8e96153452e8dd2cdfa0634a1d383a`；
  - 第二父提交（已审查开发 HEAD）：`19746c7c1e7a4be5f8e648a94a921090106384de`（其中 B-01 业务与测试验收提交为 `237eb0ffc432b82dfbd93cac01c3aba17c79a863`）；
  - 合并后完整 Git Tree 与已审查开发 HEAD 完全一致，均为 `d82da605c7e6413c2808ac77bf71ff1228683234`（`git diff --exit-code 19746c7c... main` 退出码 `0`）。
- **开发分支与七个提交完整保留**：远端及本地分支 `feat/phase12-lite-04c-02-embedding-dispatch-guard` 保持在 `19746c7c1e7a4be5f8e648a94a921090106384de`，全部 7 个开发提交（`a632918`、`b90e8c2`、`caafacd`、`1e31c03`、`516c478`、`237eb0f`、`19746c7`）均完整保留在 `main` 历史中。

### 2. 远端 CI 与 `main` 自动 Offline 证据

| Run | Run ID / Job ID | 触发方式 | 检出 SHA | 套件与结果 |
|---|---|---|---|---|
| **Run #62**（合并前） | [`51726337298`](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51726337298) / `159904752457` | `pull_request` | `19746c7c1e7a4be5f8e648a94a921090106384de` | Quick + Contracts：**SUCCESS** |
| **Run #63**（合并前） | [`51726956080`](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51726956080) / `159906747700` | `workflow_dispatch` | `19746c7c1e7a4be5f8e648a94a921090106384de` | 完整 Offline（`241.34s`，Exit `0`）：Python `5295` / TCP `15` / Java `2572` / Unit `15` / Build `PASS` / KNOWN `6` / OBSERVE `2`：**SUCCESS** |
| **Run #64**（合入 `main` 后） | [`51728729358`](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51728729358) / [`159912464670`](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51728729358/job/159912464670) | `push`（`main` 自动触发） | `f31c28b7a683c931d7c74dc3fb5614b3ef2c1e43` | 完整 Offline（`216.82s`，Exit `0`）：Python **`5295 passed`**（6 KNOWN、2 OBSERVE）、Python TCP **`15 passed`**、Java **`2572 passed`**、Frontend Unit **`15 passed`**、Frontend Build **`PASS`**：**SUCCESS** |

- 完整 Offline 验收结论严格归属 PR #17 合并后的代码基线 `f31c28b7a683c931d7c74dc3fb5614b3ef2c1e43`。后续复用 [PR #16](https://github.com/luffy-111/shop-pilot-ai/pull/16) 合入的纯文档归档仅修改 Markdown 交接文件，不触碰任何业务代码、SQL、前端或测试。

### 3. 下一阶段边界与剩余生产开放阻塞项

- **正式阶段状态**：`LITE_05C = CLOSED`、`LITE_04C_02 = CLOSED`、`NEXT_PHASE = LITE04C_03`（`NOT_STARTED`）。
- **零真实调用与零生产变更**：本轮真实 DeepSeek Chat / Qwen Embedding / Rerank 调用均为 `0`，未执行真实知识库索引，未连接大阪或东京服务器，未修改生产环境或版本标签（生产继续维持 `v1.1.0`）。
- **剩余生产开放阻塞项（均不属于本轮授权范围）**：
  1. 真实供应商分词及费用硬上界证明；
  2. 真实供应商账户额度及计费验收；
  3. 真实 DeepSeek Agent 验收；
  4. 真实 Qwen Embedding 验收；
  5. 六篇 Demo 合成知识文档真实索引；
  6. 真实 RAG 召回、引用及租户隔离；
  7. 生产 `V005–V008` 迁移；
  8. 生产派发写入端版本一致性；
  9. 生产 Demo 初始化及数据刷新；
  10. 公网 Demo 开放与新版本发布。
