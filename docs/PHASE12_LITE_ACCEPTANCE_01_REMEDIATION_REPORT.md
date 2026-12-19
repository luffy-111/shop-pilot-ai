# Phase 12 Lite-01 执行终态修复专项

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
