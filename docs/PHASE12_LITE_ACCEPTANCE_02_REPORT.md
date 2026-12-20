# Phase 12 Lite-02 工具额度与隔离验收报告

2026-12-20（上海时间） · 交付分支 `fix/phase12-lite-02-acceptance` · 仅供审查

## 基线与边界

[PR #7](https://github.com/luffy-111/shop-pilot-ai/pull/7) 合并后的 main 为 `9ca56d20b09e256cdbea9d61dbaed21bbffc085b`，父提交为 `9df14e767acc16c5a8fcb5b5dc06437b90345969` 与 `a0375c2cf2ecfb1fefd4f20e3c93c32f762944bf`。本地 main 已快进。[Quick #21](https://github.com/luffy-111/shop-pilot-ai/actions/runs/50581376915) 与 [Offline #22](https://github.com/luffy-111/shop-pilot-ai/actions/runs/50581864088) 均成功。合并后 Python 5142、TCP 15、Java 2528、前端 12 和构建通过，保留 6 KNOWN、2 OBSERVE。

保护分支 `fix/phase12-demo-execution-terminality` 保持 `70cd89167c2265aa20ff3b43687fbe39f64e3db9`，标签 v1.1.0 指向 `cd6f2fb55508e955a7dd1260787baf2ac1c7df9b`。未动 Lite-01 历史分支、原始验收报告、生产制品、前端及 Demo 开关。

## 可复用隔离环境

- 按负责人后续授权使用东京跳板到 dev-server-osaka。旧虚拟机 192.168.82.100 已停用。仅复用 MySQL 8.0.46 服务的专库 shop_pilot_lite02_test、专户 lite02_it 和独立 Redis 7.0.15（回环 55824、DB 15、48 MB、无持久化）。生产库、生产 Redis、Qdrant 与 TaskForge 不在范围内。版本结论仅针对测试实例。
- 前期仅在专库执行 V001–V005，移除 V001 的 USE 并明确指定目标库。已有环境直接复用。每次先按[统一交接第五节](CURRENT_PROJECT_HANDOFF.md)核对两个隔离标记、结构、预留余额、并发和端口。需独占测试资源，当日须至少剩余 6 次提问和 270 分预算，不清空历史数据。重启后若配置或 Redis 标记丢失，先停下核实。
- 本地 JDK 17.0.18、Python 3.11.9。经授权将测试类、应用类和已缓存的依赖临时放到 Osaka，JDK 17.0.21 运行独立 Spring Boot 测试 JVM，CPU 85%、内存 768 MB、任务 180、最长 450 秒。JDBC 回环 3306，UTC 会话。保留 45 秒执行时限。Windows 实际 FastAPI Worker 以 Fake Provider 代替外部模型。
- 重跑入口为 [DemoAcceptanceIT](../backend-java/src/test/java/com/shoppilot/demo/DemoAcceptanceIT.java) 的 main。用项目 Python 执行 `-B agent-python/tests/lite02_bridge.py`，后接 SSH 非交互命令，按统一交接设置 55921 反向和 55922 到 25822 正向转发。远端只向测试进程注入专用配置，执行 `java -Ddemo.test.port=3306 -Ddemo.test.redis=55824 -Djdk.httpclient.disableRetryConnect=true -Djdk.httpclient.enableAllMethodRetry=false -cp "lite.jar:lib/*" com.shoppilot.demo.DemoAcceptanceIT`。跨进程服务密钥由桥接器生成并经私有管道传入。以进程成功退出且输出 LITE02_PASS 为准。这套联验需独立授权和准备，不随 Offline 自动启动。
- 每轮使用独立请求标识、会话与探针，复用已存在的测试用户。先断言预留，再清理本轮夹具。结束核对专库 RUNNING 为 0，历史预留 6 行，执行 10、11 的回执保留。临时 JVM 目录、测试进程、本轮转发和本地临时包已清理。专库、账号、独立 Redis 和配置按负责人要求保留，Redis 复核 PONG。

## A01 真实 SQL 与锁竞争 · PASS

直接运行 MyBatis 的 AgentExecutionMapper.expiredDemo 和 ExecutionRecoveryService.recoverExpired。两个合法候选同截止时间按 ID 排序，换成不同时间后验证续页。无游标、带游标、空尾段回绕均验证。其他商家、非绑定用户、无预留、未来截止及已终态行不参与恢复。

独立连接锁住较早行，恢复事务限时等待失败，后续合法行先恢复。保持锁跨轮重试，释放后回绕并重新核验较早行。重复扫描无新增转换，原两笔合计 90 分仍在。首轮 first.log 的 SQL 证据保留，最终 osaka3.log 再次通过。

## A02 真实进程终止及 A03 同版缓存 · PASS

正式登录后，等待 Worker 已获取上下文、DB 为 RUNNING 且预留落库。桥接器只终止本轮 Worker 子进程并等待退出，Java、MySQL 和 Redis 保持运行。最终复跑记录如下。

| 故障点 | Worker PID | HTTP | 终态 | 回执数 |
|---|---:|---:|---|---:|
| 内部直调后 | 22640 | 200 | INTERRUPTED | 2 |
| 响应头之前 | 23516 | 502 | INTERRUPTED | 0 |
| SSE 200 且已读首字节 | 20160 | 200 | INTERRUPTED | 0 |

三次均验证 finished_at、无助手消息、单笔 45 分保留、Runtime 登记释放、旧 Grant 校验失败且直调返回 403。重启独立 Worker 后正常请求成功。已发出的 HTTP 200 只说明流已建立。

Redis 实测登录会话 TTL 在 1–7200 秒内，缩短自建会话 TTL 后 Demo 和普通用户访问各返回 401。独立一秒探针自然过期。Grant 与反向索引 TTL 均在 1–210 秒内，恢复后双键撤销。未等待整段 Grant 自然过期。

## A04 工具额度 · PASS

**复现一项服务端缺陷（高优先级）。** 持有效 Grant 直接调内部接口，绕过 Python 后执行 10 在 MySQL 留下序号 1、2、3 三条 SUCCEEDED。原回执路径仅执行全局 5 次限制。执行 11 修复后只留下两条。产品上限保持每次 4 Chat、2 Tool、45 秒、并发 2，每日 8 问、100 Chat、500 分。

[InternalToolReceiptExecutor.claim](../backend-java/src/main/java/com/shoppilot/backend/service/InternalToolReceiptExecutor.java) 在原事务持有执行锁，优先处理已有回执。仅新调用按商家、用户和执行 ID 读取 DemoPolicy.limits，在插入 PENDING 前并行约束全局上限和当次预留。失败和未决序号也计入。SalesSummaryToolService 注入同一执行器，保留上下文 Permit 校验。普通商家无 Demo 预留，继续执行全局规则。

| 真实请求 | 最终证据 |
|---|---|
| 正式 HTTP → Python → Fake Provider → 内部 list_products → MySQL | Demo 提议 1、2 次，分别有 1、2 次工具请求及成功结果回执，均 HTTP 200、SUCCEEDED |
| 单回复同时提议 3 次 | Python 整批拦截，内部工具请求和回执均为 0，SSE HTTP 200，执行 FAILED |
| 直接用有效 Grant 请求内部 HTTP | 首次及同参重放 200，异参同 ID 400。两个不同请求竞争最后一席，200、400 各一。满额重放 200，第三个新调用 400，回执总数 2 |
| 普通商家 | 同批 3 次全部成功，3 条结果回执，未建立 Demo 预留 |

失败调用计数由 BusinessReadOnlyToolsTests.failedCallsCountAndReplayDoesNotDispatchAgainAtDemoLimit 定向验证，两次失败后重放不再查询，第三个新调用被拒。未在真实数据库注入业务查询故障。list_products 不要求上下文销售 Permit，相关校验由 ContextSalesPermitTests 及 SalesSummaryToolServiceTests 覆盖。未将模拟查询或历史 Permit 测试计作本轮 HTTP。

## A05 证据矩阵

| 范围 | 来源与判定 |
|---|---|
| V001–V005、DemoSeed、身份绑定、登录 | PASS，前期专库迁移，本轮复用种子、绑定身份及真实登录，A01 排除非绑定行 |
| 多租户、只读、写拒绝 | PASS，复用[原始报告](PHASE12_LITE_ACCEPTANCE_01_REPORT.md)第 3–7 节，相应权限路径未改动 |
| 每日问题、Chat、预算、并发 | PASS，原报告 S1–S5。8 问预留 32 Chat、16 Tool、360 分，第 9 问 429。最后一席竞争 200/429，缩小 Chat 与金额上限后拒绝超额，并发 2 时第 3 个请求 429 |
| 工具额度、恢复及余额 | PASS，A01–A04。六笔 Demo 各占 4 Chat、2 Tool、45 分，共 24 Chat、12 Tool、270 分。含失败和中断，预留数与实际调用数分别核算 |
| 超时、Java 独立重启、客户端取消 | PASS，复用[Lite-01 修复报告](PHASE12_LITE_ACCEPTANCE_01_REMEDIATION_REPORT.md)的 R1 证据，JVM 27176 → 9296，真实客户端头前及流中取消，Fake HTTP Worker，4 笔共 180 分。与早期 Spring 上下文重建分列 |
| 迟到授权及响应 | PASS，本轮 A02 验证旧 Grant。迟到 Permit、Receipt、Finish 的锁内校验及终态保护沿用 R1 第 7 项的分层证据 |
| Python 进程强杀、同版 Redis、游标公平性 | PASS，本轮 A01–A03 在同一套隔离资源实测 |

## 失败和复跑记录

日志保存在本地忽略目录 `runtime-data/lite02/`，未上传带环境细节的原始日志。

1. first.log 的 A01 通过，登录 HTTP 503 AUTH_STATE_UNAVAILABLE。原异常被统一映射，无法从首轮日志还原唯一原因。session-cold.log 在相同隧道用项目会话服务复现 1/5 失败，3651 ms，异常链为 RedisCommandTimeoutException → RedisConnectionException → RedisConnectionFailureException。其余 4 次成功，TTL 7199。cold.log 的冷 GET 耗时 1398–2346 ms。跨跳板冷连接存在超时风险，最终同机读标记 28 ms，未修改生产超时。
2. resume1.log 客户端 8 秒超时，随后核对专库发现第三条成功回执。resume2.log 修复后并发返回 503/200，回执 2 条。将一秒锁等待限定到游标场景。resume3.log 跨跳板往返约 220–266 ms，执行超出 45 秒，两个请求均 403。未放宽权限和时限。
3. osaka1.log 的 A01 通过，Java 端口 55922 绑定失败，改为远端 25822。osaka2.log 通过。补充会话过期、旧授权 HTTP 拒绝及总预留断言后 osaka3.log 输出 LITE02_PASS。

## 回归与结论

| 日志 | 结果 |
|---|---|
| target-java.log / target-py.log | PASS，Java 315、Python 11 |
| Quick.log | PASS，Python 221、Java 36、前端 12 |
| Contracts.log | PASS，Python 111、Java 14 |
| Offline.log | PASS，Python 5142、TCP 15、Java 2529、前端 12、构建成功，254.78 秒 |

通过 `pwsh -NoProfile -File scripts/check.ps1 -Suite Quick` 及分别替换为 Contracts、Offline 执行。各套件有重叠，不累加。保留 KNOWN 的 R01-on、R03-on、R06-on、R06-off、R09-on、R10-on 和 OBSERVE 的 K06、K07。浏览器测试 NOT_RUN。

**ACCEPTANCE_01_ISOLATED_CORE = PASS**。仅限数据库、权限、工具额度和执行可靠性。原始 Acceptance 01 仍为 NOT_PASS。模型输入 Token 与真实费用硬上界未完成，六篇知识文档真实索引、真实模型及 Agent/RAG 联验 NOT_RUN。未执行生产 V005、生产建号、部署或开放入口。等待独立审查。
