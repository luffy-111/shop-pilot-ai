# Phase 12 Lite-01 执行终态修复专项

> 下面保留 Lite-01 本地交付时的状态。最新基线、进程级联验与回归结果见文末 R1 补验。

2026-12-19（Asia/Shanghai）。范围限 Demo 执行在 SSE 建流失败后的清理和过期恢复。本地评审材料，未发布。原 [Acceptance 01](PHASE12_LITE_ACCEPTANCE_01_REPORT.md) 仍为 `NOT_PASS`，本专项不关闭 Phase 12 Lite。

## 接手及复现

- 接手时工作树及暂存区干净，仅一个 worktree。归档分支 `docs/frontend-release-closeout` 为 `78245b1a170cf29efb385385ce47739191f917c1`，[PR #6](https://github.com/luffy-111/shop-pilot-ai/pull/6) 为未合并 Draft，仅含文档。已在归档分支读取最新交接及前端发布报告，未合并归档。
- fetch 后 main 与 origin/main 均为 `482a59a427a4a38308118f37afac40eb5575bce8`，包含 #3、#4、#5。标签 v1.1.0 仍指向 `cd6f2fb55508e955a7dd1260787baf2ac1c7df9b`。
- 从 main 新建 `fix/phase12-lite-01-terminality`，以 cherry-pick -x 将保护分支 `fix/phase12-demo-execution-terminality` 的 `70cd89167c2265aa20ff3b43687fbe39f64e3db9` 引入为 `32d8d02642253cd6eed4a33555c1903b77b0065c`。保护分支、原始报告及原始证据保持不变。历史 84 项测试未计入本次统计。
- 原始 `runtime-data/acceptance-01/evidence/` 有 47 个文件。`defect-stuck-running.txt` 中 8、10 为 RUNNING，9 为 INTERRUPTED。
- 在 482a59a 上新增真实 TCP 断连测试。第一次启动缺少项目要求的 JDK 17 禁重试参数，被启动保护拒绝。补齐参数后，Fake Worker 收完 POST 不发响应头直接退出，建流失败已记录，8 秒内 active 仍未归零。相同用例在修复后通过。
- 另用 482a59a 的独立源码副本运行回环 HTTP 和真实库对照。仅将后续竞争阶段所用的新 Mapper 查询换为旧版已有的 expired 查询以便编译，并在等待结束打印计数。退出和超时占满两个名额后第三次请求返回 429，等待 25 秒仍见 `expired_running=2, reservations=2`。旧版关闭超过排空期限，记录 1 个在途操作，确认进程身份后终止了该对照测试 JVM。未将其记为正常结束的测试。

## 根因及修复

1. AgentExecutionService 在派发前提交 RUNNING、用户消息及 demo_reservation。DemoPolicy 在商家行锁下按商家和用户统计 RUNNING。旧逻辑中即使请求已返回 504，数据库记录仍占并发位。
2. AgentExecutionCoordinator 在建流失败时进入 PRE_STREAM_FAILED，没有可信 SSE 结果，无法用正常 Finish 推断 Worker 已停止。原 AgentStreamClient 对已异常结束且从未接管响应体的请求可能持续报告 UNCONFIRMED。AgentExecutionRegistry 因而无法确认本地退出。Python J01 的 admission、取消及 deadline 约束无法在进程被杀后替 Java 提交终态。
3. 全局 execution.recovery.enabled 默认关闭。依赖下次同会话 Start 做隐式恢复会受到 Runtime 未决保护阻挡。即便本地 HTTP 槽位已清理，数据库仍需要独立的过期扫描。
4. AgentStreamClient.java 在停止、网络 future 异常结束、尚未开始接管 body 时确认本地资源清理。迟到 bodyHandler 与 cleanup 互斥并拒绝创建新流。活跃读取、关闭失败、已接管的 body 继续走原资源核实逻辑。该确认只证明 Java 本地清理，不证明远端已经停止。
5. ExecutionConfig.java 复用 ExecutionRecoveryLifecycle。全局恢复开启时沿用原路径。全局关闭时，仅执行 Runtime 已开启且两个 Demo ID 均为正才自动启动专项恢复。补充 Runtime 条件是为了避免 DemoSeed 非执行进程因加载相同身份启动扫描。AgentExecutionMapper.java 的 expiredDemo 将已绑定商家、用户、执行 ID 与 V005 预留同时匹配，仅选 CHAT_API、RUNNING、deadline_at 已到的记录。ExecutionRecoveryService.java 复用原有恢复轮次和资格核验。没有扩大普通商家恢复范围。
6. 建流前连接拒绝、断连、超时保留原 HTTP 分类。即使明确连接失败，也统一在业务截止点后完成数据库中断，避免引入第二套 Finish。正常慢执行、未到期结果未知、SSE 已建立后的协议决策均保留既有规则。没有重发 POST、重做工具、退款或补造助手消息。

## 时间与竞争边界

- Java 响应头预算 10 秒，受更早的业务截止时间约束。Demo 默认 45 秒，可配置 1–180 秒。普通执行仍为 180 秒。测试使用 18 秒，以便独立验证 10 秒响应头超时与尚未过期的业务执行。
- 启动立即扫描，之后每轮结束 5 秒再扫描。每轮最多 100 个候选，5 秒为新阶段的准入预算，已准入的事务需安全结束。健康空闲环境通常在截止后下一轮恢复。数据库故障、锁等待、积压或提交结果未知时不能保证固定的墙钟上限。
- ExecutionRecoveryVerifier 独立事务按会话、执行顺序锁定，核对租户、用户、会话、执行、请求、来源、状态和截止点。核实失败或 UNKNOWN 不交付写入资格。恢复写事务重新取锁、核对资格及当前时钟。条件 UPDATE 要求相同归属、ID、RUNNING、CHAT_API 且 deadline_at 不晚于本次 Java 时间，写入 INTERRUPTED / AGENT_TIMEOUT、finished_at，同事务处理失败轮次和会话时间。
- 先到的合法终态保留。提交确认后执行旧 Grant 撤销，确认撤销或已不可用才向 Registry 发布匹配全部身份的恢复证明，本地任务和 HTTP 退出仍须单独确认。保留提交不明和撤销不明时的保守保护。原 P01、Attempt / Permit、P02 的授权及回执幂等机制不变。恢复不会重新分发业务。

## 专项验证与复跑

- AgentStreamClientTests.settledBeforeHeadersReleasesLocalSlotAndFencesLateBody 包含建连超时、连接重置、响应头超时和迟到 body 回调。AgentExecutionRuntimeTcpTests.workerExitsAfterPostBeforeHeadersReleasesLocalResourcesWithoutInventingFinish 经过真实 HTTP，核对单次 POST、本地 active 归零、没有伪造 Finish。
- ExecutionRecoveryLifecycleTests.boundDemoSchedulesRecoveryOnlyInExecutionRuntime 检查三组开关组合。ExecutionRecoveryServiceTests.demoBindingUsesOnlyReservedCandidatesAndExistingVerification 检查身份限定查询及既有资格路径。已有 Coordinator、Recovery、Runtime 和 Grant 测试覆盖慢执行、正常 EOF、流中断、取消、已有终态、提交未知、撤销异常、授权及普通商家处理。
- DemoSeedIT 与 DemoTerminalityIT 各用全新的临时 MySQL 8.0.46 和 Redis 8.12.2。仅回环随机高端口、UTC、数据库 shop_pilot_auth_test、Redis DB 15，无既有数据。MySQL 每次新建空目录，禁用 X Protocol。仅在内存替换 V001 唯一 USE 目标，依序加载 V001–V005。无真实模型、向量服务或外部业务调用。
- DemoTerminalityIT.preHeaderFailuresReleaseSlotsAndKeepReservations 使用真实登录、建会话、Java HTTP、Fake Worker、真实 MySQL 及 Redis。最终联验端口 MySQL 50343、Redis 50344。Worker 收完请求后退出返回 502，保持静默返回 504。未到期时恢复数为 0，两条记录仍为 RUNNING，第三会话 429，无新增预留或派发。周期扫描后两条均为 INTERRUPTED / AGENT_TIMEOUT，finished_at 不早于 deadline_at。迟到 Grant 在 verifyContext 被拒绝，迟到成功 Finish 仍返回 INTERRUPTED，没有助手消息。
- 关闭 Fake Worker 后原会话和第三会话分别重新准入，均到达明确拒连路径 503。关闭应用上下文，等待两个截止点。两个恢复服务用栅栏同时处理同一候选，仅一个成功。重建执行应用上下文后，启动扫描处理最后一条，重复扫描为 0。最终 4 个合法中断、4 条原用户消息、0 条新增工具回执、4 个反向 Grant 键均不存在。4 笔预留各保留 4 Chat、2 Tool、45 分，共 180 分。取消不退款沿用原始执行 9 的证据，本次未重复真实客户端取消。
- 首轮三执行场景通过。扩展竞争测试首次把纳秒 Instant.now() 传入 Mapper，触发 DATETIME(3) 精度拒绝。测试改用应用的 Clock.tickMillis，未放宽生产校验。最终在与工作树相同的 Java 源码副本上完成四执行场景，耗时 61.19 秒。重启采用同一 JVM 内销毁和重建完整 Spring 上下文；Worker 异常退出采用收完 HTTP 后无响应关闭连接。未重演 OS 强杀真实 Python 或整机重启。
- 本机忽略目录 `runtime-data/terminal-check/` 保留 red.log、red-db.log、target.log、seed.log、it1.log、it2.log、it3.log 和各套件日志。一次性进程已结束，测试数据目录随实例销毁。原证据目录未写入。

复跑时按 [Phase 12 Lite](PHASE12_LITE.md) 的 DemoSeedIT 要求准备全新回环库，创建 demo_test_guard(marker CHAR(36)) 并写入单个随机 UUID。另起空的回环 Redis，在 DB 15 将 terminal-it-guard 设置为相同 UUID。仅在独占的临时实例上设置 TEST_PORT、TEST_REDIS_PORT、TEST_MARKER，从 backend-java 运行下列命令。每轮结束销毁自有临时实例，不复用已有测试库。

```powershell
mvn -o -B '-DargLine=-Djdk.httpclient.disableRetryConnect=true -Djdk.httpclient.enableAllMethodRetry=false' '-Dtest=DemoTerminalityIT' "-Ddemo.test.port=$TEST_PORT" "-Ddemo.test.redis=$TEST_REDIS_PORT" "-Ddemo.test.marker=$TEST_MARKER" test
```

## 回归与结论

代码提交 `4ef43e34f0422bb65c1212bbda8f56f8a4a16dbe`。最终联验副本中所有变更的 Java 文件已与工作树逐一比较哈希，相同。初次定向 475 项通过，后补 3 组运行时条件验证，最终 Offline 对应 15 个定向类共 478 项通过，已包含在 Java 总数中。各套件有重叠，不累加为独立测试总数。

| 检查 | 结果 |
|---|---|
| AgentStreamClientTests | PASS 77 |
| ExecutionRecovery 系列 | PASS 151（9 Batch3、64 Commit、14 Lifecycle、2 Schedule、8 Service、54 Verifier） |
| DemoPolicyTests / ExecutionGrantServiceTests | PASS 18 / 47 |
| AgentExecutionRuntimeTcpTests | PASS 3 |
| DemoSeedIT / DemoTerminalityIT | PASS 1 / 1，独立于 Offline |
| Quick | PASS Git、暂存检查、Python 221、Java 36、前端单测 12 |
| Contracts | PASS Python 111、Java 14 |
| Offline | PASS Python 5142、J01 TCP 15、Java 2521、前端单测 12、构建 |
| Browser | NOT_RUN，前端及接口契约未变 |
| 旧 ExecutionRecoveryIT | NOT_RUN，原有夹具锁定非回环地址，未改保护条件。本次真实库由独立 DemoTerminalityIT 验证 |

保留 R01-on、R03-on、R06-off、R06-on、R09-on、R10-on 六项 KNOWN 和 K06、K07 两项 OBSERVE。未改冻结集、权限或跳过规则。Quick 和 Contracts 在扩展 IT 修正时间精度之前执行，该测试不在这两个套件的运行列表内。最终 Offline 已编译修正后的 IT，真实库另行执行。

本地运行入口为 `pwsh -NoProfile -File ./scripts/check.ps1 -Suite Quick`，同样执行 Contracts 和 Offline。报告中真实库部分须单独执行。未运行真实 Provider、生产环境或前端 Browser，未推送、创建 PR、合并、部署或改标签。前端归档由 #6 管理，本分支未改 CURRENT_PROJECT_HANDOFF.md，避免覆盖未合并的交接。

**PHASE12_LITE_01 = READY_FOR_REVIEW**

仅限上述错误恢复与终态语义。建议下一步先独立审查恢复范围、并发竞争和证据。工具上限 HTTP 验收、输入 Token 与费用硬上界、六篇文档真实索引、真实 Agent/RAG、生产 V005 和开放 Demo 均未在本次执行。

## Lite-01-R1 正式审查补验（2026-12-19 至 12-20，上海时间）

接手 HEAD 为 `0134ad0364af5d08548c5d44adb1eddb0e9684f0`，工作树及暂存区干净。fetch 后确认 [PR #6](https://github.com/luffy-111/shop-pilot-ai/pull/6) 已合并。482a59a 之后仅增加归档提交 78245b1 和合并提交 9df14e7，文件仅为 CURRENT_PROJECT_HANDOFF.md、FRONTEND_REDESIGN_RELEASE_REPORT.md。[Quick #18](https://github.com/luffy-111/shop-pilot-ai/actions/runs/50322504522) 和 [Offline #19](https://github.com/luffy-111/shop-pilot-ai/actions/runs/50488225797) 均通过。main 快进至 `9df14e767acc16c5a8fcb5b5dc06437b90345969`，开发分支普通合并为 `5f4b4329ed558c623c24e838b60cb8e68147eb16`。原三个提交、70cd891 保护分支、v1.1.0、NOT_PASS 原报告（blob 43d0f130312e829096550464790e514ae813b2da）和原 47 个证据文件保留。上轮 red-db.log、it3.log 未覆盖。

### 十项代码审查

生产代码路径相对于 backend-java/src/main/java/com/shoppilot/backend，测试从 backend-java/src/test/java 下按类名查阅。

| 核查项 | 实现与证据 |
|---|---|
| 1. 身份及预留 | config/ExecutionConfig.java:31–44 判定是否启动扫描。mapper/AgentExecutionMapper.java:154–165 按执行、商家、用户三个 ID 联结 V005，同步限定绑定双 ID、CHAT_API、RUNNING 和 deadline_at。ExecutionRecoveryLifecycleTests:81、ExecutionRecoveryServiceTests:22 及上轮 DemoTerminalityIT 覆盖。 |
| 2. 普通商家 | service/ExecutionRecoveryService.java:53–84 在全局恢复关闭时只查 expiredDemo，无双 ID 则跳过。显式维护 recoverSelected 保持原有资格检查。见 demoBindingUsesOnlyReservedCandidatesAndExistingVerification 和 DemoPolicyTests.pinsBothIdsAndPreservesRegularMerchants。 |
| 3. 未到期保护 | service/ExecutionRecoveryVerifier.java:66–87 锁后取时，service/AgentExecutionService.java:523–532 及 Mapper:128–137 再次核对截止点。matchingFutureDeadlineIsNotApplicable、上轮未过期恢复数 0、R1 两次取消后的 RUNNING 观察验证该边界。 |
| 4. 事务及状态 | 资格及写事务均先锁会话再锁执行。AgentExecutionService.java:433–457 复核单次资格、归属、原 request_id 和 deadline_at。沿用 RUNNING 条件更新，无独立版本号字段。见 ExecutionRecoveryVerifierTests 和 ExecutionRecoveryCommitTests。 |
| 5. 并发恢复 | ExecutionRecoveryService.java:132–148 同一实例轮次互斥。跨恢复者由数据库锁与条件更新裁决。上轮 DemoTerminalityIT.race 两个独立服务只成功一次，重复扫描为 0。 |
| 6. 本地资源 | agent/client/AgentStreamClient.java:179–185、230–236、307–314 对建流前异常确认本地清理并阻挡迟到 body。service/AgentExecutionRegistry.java:219–258 要求身份匹配、本地退出及确认凭据。释放本地 HTTP 槽位不重新 Start，不改变数据库并发或预算。见 AgentStreamClientTests:220、AgentExecutionRuntimeTcpTests:32、AgentExecutionRegistryTests:23、98 和 R1 四次请求四次派发。 |
| 7. 迟到调用 | AgentExecutionService.java:327–344 保留已有终态。controller/InternalSalesSummaryController.java:60、78 先验证授权，context/ContextSalesPermit.java:55–79 检查 Attempt，service/InternalToolReceiptExecutor.java:235–261 锁后复核 RUNNING 和截止点。上轮 assertLateFinishFenced 验证旧 Grant 与迟到 Finish。历史 Phase11PythonHistoryIT.java:449–482、492–505 验证 P01、Permit、P02 拒绝旧 Grant，原回执不变，见 [Phase 11 验收](PHASE11_AGENT_PLAN.md#runtime-recovery-p1-实施验收)。R1 未重跑这组真实集成。 |
| 8. 授权撤销 | AgentExecutionService.java:461–475 确认提交后撤销，确认撤销或旧 Grant 已不可用后才发布恢复证明。见 ExecutionGrantServiceTests:56、ExecutionRecoveryLifecycleTests:206。 |
| 9. 未知结果 | ExecutionRecoveryService.java:104–124 不给 UNKNOWN 写资格。AgentExecutionService.java:483 起处理提交核实，不从连接异常推断回滚，保留撤销不明时的本地保护。见 ExecutionRecoveryCommitTests:108、118、197、240 及 uncertainReadNeverReturnsAnEligibilityReceipt。 |
| 10. 预算 | service/DemoPolicy.java:59–91 在商家锁内核算。AgentExecutionService.java:116–162 在创建事务内预留，恢复不更新预留。Lite-01 和 R1 分别验证四笔 180 分，使用不同空库。 |

### R1 发现及最小修复

代码提交 `d6a7d42d3a2bf544af665ca8fdff9b7c5224d0f6`。真实客户端关闭已建立的 SSE 后，Tomcat 报告写线程在 AsyncListener.onError 返回后调用 AsyncContextImpl.complete，堆栈指向原 ChatStreamController.finishWriting:183。controller/ChatStreamController.java:141–195 增加容器结束标记。错误、超时、完成回调开始后，写线程不再重复 complete。若回调与 complete 竞争，仅在已观察到容器结束信号时处理 IllegalStateException，其他异常继续抛出。仍保留 writeScopeEnded 和容器 onComplete 两个条件。未改业务状态机、接口、授权或重试策略。

### 进程、取消与预算

新增 `com/shoppilot/demo/DemoProcessTerminalityIT.java`。按上文 DemoTerminalityIT 的准备步骤使用另一组全新回环库和两个相同的随机标记，改用 `-Dtest=DemoProcessTerminalityIT`。在 Windows JDK 17 上单独运行，避免共享 Maven 输出目录。最终隔离构建副本的控制器和测试文件已与工作树逐一核对哈希。

| 类型 | 状态 | 范围 |
|---|---|---|
| 同 JVM 的 Spring 上下文重建 | PASS | Lite-01 的 DemoTerminalityIT 原始记录 |
| 独立 JVM 异常退出及重启 | PASS | R1 进程 27176 → 9296，保留同一临时 MySQL 8.0.46 端口 55723、Redis 8.12.2 端口 55724、DB 15 |
| Fake Worker HTTP 故障 | PASS | 回环服务读完 POST，用闩锁控制响应头及连接结束，Worker 留在测试进程 |
| 真实 Python Worker 进程故障 | NOT_RUN | 没有强杀 Python，J01 TCP 离线套件也不作此证明 |

1. 测试并发上限 1，业务期限 8 秒。建流前等 Worker 收完 POST，再由客户端取消未完成的 HTTP future。保持 Worker 未返回时观察 RUNNING，再让对端无响应退出，到期后为 INTERRUPTED / AGENT_TIMEOUT，finished_at 不早于截止点。
2. 建流后确认 HTTP 200、SSE 类型及首个事件字节，主动关闭响应体。对端受闩锁控制时观察 RUNNING，随后让流无 done 结束，最终 INTERRUPTED。两个观察窗口各 500 毫秒，不外推所有网络时序。两次取消均等数据库终态及 Runtime 登记释放后再发起下一请求。客户端断开本身不作远端停止证明。
3. 第三次 Worker 已收到请求且数据库仍 RUNNING 时，强制结束测试创建的 Java 子进程。停机期间确认记录已过期且仍 RUNNING。停机前、截止后及重启后均为 3 笔、12 Chat、6 Tool、135 分。新进程启动扫描后旧执行为 INTERRUPTED / AGENT_TIMEOUT。第四次使用原登录态和会话进入 Worker，收到预期的空响应断连 502，随后到期恢复。共四次 POST，四条终态 INTERRUPTED，四笔预留共 16 Chat、8 Tool、180 分。

### Redis 兼容性

[OCI 既有审计](OCI_V1_RELEASE_GATE.md) 第 59 行记录原生 Redis 7.0.15、历史 Docker 7.4.12。当前交接记录生产 DB 14，没有重新确认现场补丁版本。原 Acceptance 01 使用 7.4.2，此次为 8.12.2、DB 15。ExecutionGrantService.java:50–72 的既有 Lua 使用 GET、EXISTS、SET PX、PTTL、DEL。修复复用撤销脚本，没有新增命令、脚本或客户端依赖。源码兼容性审查通过，未连生产，未重跑 7.0.15 同版实例。

### 失败记录及复跑

本机日志位于 `runtime-data/terminal-check/r1/`。首轮 first.log 在并行 Maven 重编译期间后继 JVM 找不到测试入口类，同次 Surefire 输出定位到容器重复收尾异常。随后隔离 Maven 目录。second.log 业务断言通过，但 Windows 占用重定向日志，JUnit 临时目录清理失败，改由子 JVM 日志框架管理文件。third.log 在数据库可见终态后立即发下一请求，未等到第三次派发。改为显式等待 Runtime 登记释放，不重试业务请求，不放宽断言。fourth.log 最终 1 项通过，0 失败、0 错误、0 跳过，65.66 秒。测试确认子进程日志存在启动记录且未再出现 AsyncContextImpl.complete 异常堆栈。临时实例已退出，临时数据、构建副本及本次下载包已清理。

### R1 回归结论

| 检查 | 结果 | 本地证据（相对 runtime-data/terminal-check/r1） |
|---|---|---|
| Java 定向 | PASS，22 个类共 537 项，无失败、错误或跳过 | target.log |
| 进程联验 | PASS，DemoProcessTerminalityIT 1 项 | fourth.log |
| Quick | PASS，Python 221、Java 36、前端 12 | final-Quick.log |
| Contracts | PASS，Python 111、Java 14 | final-Contracts.log |
| Offline | PASS，Python 5142、独立 J01 TCP 15、Java 2521、前端 12、构建成功 | resumed-Offline.log，206.79 秒，退出码 0 |

首轮 Offline.log 在并行联验写入 runtime-data 时，test_phase11_stage3_second_batch.py:142 的目录快照一致性断言失败。清理临时实例后串行复跑，final-Offline.log 在会话暂停时仅记录到 Java 阶段，不作为通过证据。恢复后重新执行完整 Offline 通过。六项 KNOWN 和两项 OBSERVE 保持上文清单，未改断言、跳过规则或冻结集。套件有交集，不累加。

**R1 结论为可提交 Draft PR 审查。** 本轮没有操作生产环境、执行生产迁移、调用真实模型、修改前端或开放 Demo。Browser、同版 Redis 7.0.15、真实 Python 进程故障未执行。Phase 12 Lite 仍未关闭。工具上限、费用硬上界、真实索引和 Agent/RAG 联验保持独立后续任务。

## Lite-01-R2 最终边界审查（2026-12-20）

基线为 PR #7 的 d4f2384，[Quick #20](https://github.com/luffy-111/shop-pilot-ai/actions/runs/50580027020) 已通过。以下结果区分 R2 定向验证和 R1 历史联验。

### R2-01 SSE 生命周期

核对 [Jakarta Servlet 6.1 异步处理规则](https://jakarta.ee/specifications/servlet/6.1/jakarta-servlet-spec-6.1) 和项目实际 Tomcat 11.0.27 的 CoyoteAdapter、AsyncContextImpl、AsyncStateMachine 字节码。未处理的超时进入容器错误处理，监听器及错误页没有接管时由容器完成请求，完成阶段触发 onComplete。控制器设置 setTimeout(0)，正常路径仍由写线程 complete。onError 或 onTimeout 唤醒输出等待、断开下游，写线程避免重复完成。捕获范围仅限 async.complete()，关闭标记未置位时重新抛出 IllegalStateException。

AgentHttpDelivery 的两个同步标记分别记录写线程退出和 Servlet 完成。先收到 onComplete 会唤醒仍在等待的写线程，先收到 writeScopeEnded 则等待容器回调。重复通知不抵消已有标记。AgentExecutionRuntime 等待 HTTP 结束，Registry 另核验任务退出、传输清理、Worker 和持久化证据。断开本身不产生业务撤销证明。ChatSseAsyncTimeoutTests 使用真实嵌入式容器和短超时，AgentHttpDeliveryTests 覆盖双回执与 Finish 进行中断开。未改 SSE 代码。

### R2-02 Demo 周期扫描公平性

原 Acceptance 01 第 7.5 节实测两个会话同时 RUNNING，第三个请求被拒。默认并发 2，批量上限 100，单轮预算和资格事务超时均为 5 秒。首条锁等待反复耗尽预算或核验返回 UNKNOWN，会让每次从头开始的周期扫描都错过第二条。修复前两候选测试第二轮再次抛出 QualificationUncertainException。该复现使用可控时钟和模拟核验结果，没有在真实数据库制造持续锁等待。

仅 Demo 轮次在互斥区内记录上次尝试的 (deadline_at, id)。下一轮按相同顺序从该位置之后查询，空尾段回到开头，未满整页且完成遍历后清空位置。NOT_APPLICABLE 继续遍历，资格或提交异常照常上抛。位置不代表恢复资格，每次重新扫描、锁定核验。全局扫描和显式恢复不读写此位置。覆盖同截止时间、超时、UNKNOWN、提交异常、空尾段回绕和 MyBatis 参数绑定。

保证范围为进程持续调度、能读出候选且后续会话能取得锁。整个查询不可用或所有候选持续被锁时无法保证进展。启动检查仍按原规则传播异常，进程重启后从头扫描。没有新增重试或调度器。

### R2-03 恢复启用条件

生产 recoverExpired 仅由 ExecutionRecoveryLifecycle 的启动和定时入口调用。DemoSeed 明确关闭两个开关。AgentExecutionStatusService 只对已鉴权的单条过期执行走 recoverSelected，保留原行为。直接调用服务的测试不创建后台任务。

Spring 布尔转换接受 on、1，但 Runtime 的 ConditionalOnProperty(havingValue="true") 只接受忽略大小写的 true。绑定双 ID 时两项反例均复现了多创建一个恢复生命周期。ExecutionConfig 现与 Runtime 使用相同字符串匹配，保留全局开关的独立语义。六组条件用例通过。

### R2 测试记录

首次手动定向命令遗漏 JDK 17 HTTP 重试策略启动参数，339 项中 17 项报错。按 scripts/check.ps1 的 argLine 重新执行，未放宽断言。最终结果如下，套件有重叠。

| 检查 | 结果 |
|---|---|
| Java 定向 | PASS，20 个类 342 项，0 失败、错误或跳过 |
| Quick | PASS，Python 221、Java 36、前端 12 |
| Contracts | PASS，Python 111、Java 14 |
| Offline | PASS，Python 5142、J01 TCP 15、Java 2528、前端 12、构建通过，155.52 秒 |

保留 6 项 KNOWN 和 2 项 OBSERVE。R1 的 MySQL 8.0.46、Redis 8.12.2、独立 JVM 重启、HTTP 取消和 Fake Worker 故障联验保留历史 PASS。R2 未重跑这些联验，新游标 SQL 只验证了 MyBatis 生成和参数映射。真实 Python Worker 强杀、Redis 7.0.15 同版联验列入 Acceptance 01 最终补验，均为 NOT_RUN。真实模型调用为 NOT_RUN。未部署或开放 Demo。
