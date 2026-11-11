# V15-B Java-Python Agent 内部通信契约

- 版本：v1.0
- 阶段：V15-B
- 状态：负责人已确认核心方案及默认参数
- 前置阶段：V15-A
- 本阶段原则：先完成内部通信闭环，不接入真实模型，不开发公开接口

## 1. 项目目标

V15-B 的目标是建立 Java 后端与 Python Agent 之间完整、可靠、可验证的内部执行通信链路。

本阶段使用确定性 Mock Agent，不调用任何真实大模型。

最终实现：

1. Java 创建执行并管理生命周期。
2. Java 向 Python 派发执行任务。
3. Python 通过 P01 获取可信执行授权。
4. Python 执行确定性 Mock。
5. Python 通过内部 SSE 返回执行事件。
6. Java 校验事件并调用 V15-A 持久化服务。
7. 数据库事务提交后确认执行成功。

Java 是执行状态、授权和业务数据持久化的唯一权威。

## 2. V15-A 既有契约保护

以下规则不得由 V15-B 擅自修改：

- execution_source 使用 CHAT_API。
- 执行 deadline 为 started_at + 180 秒。
- Grant TTL 为 210 秒。
- Grant 使用 32 字节随机值及 SHA-256 摘要。
- Grant 双键结构及不续期规则保持不变。
- Java Clock 是执行期限的权威时钟。
- 执行创建、USER 消息及序号更新遵循既有事务规则。
- Finish 事务负责 ASSISTANT 消息及执行终态。
- 已提交终态不可覆盖。
- 未知 Token 用量保持 NULL，不得伪造。
- 迟到成功不能覆盖 INTERRUPTED。
- 不确定的提交结果不得自动重试。

## 3. 阶段拆分

### V15-B1：内部认证与 Grant 适配

- 接通 Java 和 Python 双向内部服务认证。
- 实现 P01 可信身份解析。
- Python 不得自行提供可信 merchant_id、user_id。
- Java 从服务端 Grant 和数据库记录恢复可信身份。
- 重新验证登录态、商家、用户、会话、执行、requestId、purpose 和 deadline。
- Redis 不可用时必须拒绝授权。

### V15-B2：内部 HTTP 与 Mock Agent

- Java 使用 JDK 17 HttpClient。
- Python 使用 HTTPX。
- Python 使用现有 FastAPI。
- 实现确定性 Mock Agent。
- 不调用真实模型、业务工具或数据库。
- 不伪造 sources 和 Token 用量。

### V15-B3：内部 SSE

事件类型：

- status
- delta
- sources
- error
- done

事件必须按顺序处理。

内部事件序号与数据库 seq_no 完全独立。

同一个执行不能重复处理事件。

done 只能出现一次。

EOF 没有 done 不代表成功。

SSE 心跳不能延长执行期限。

### V15-B4：结果校验与持久化

Java 必须：

1. 验证 SSE 事件结构。
2. 验证 execution_id 和 requestId。
3. 验证事件顺序及终态。
4. 调用 V15-A Finish 服务。
5. 完成 ASSISTANT 消息和执行终态事务。
6. 确认数据库提交成功。

Python 的 done 不等于 Java 的持久化成功。

### V15-B5：跨服务真实集成验收

完成 Java、Python、MySQL、Redis 的完整测试。

覆盖认证、授权、并发、防重、SSE、断流、事务回滚和资源清理。

## 4. 双向内部认证

配置：

- JAVA_TO_PYTHON_SERVICE_KEY
- PYTHON_TO_JAVA_SERVICE_KEY

要求：

- 两个方向使用独立密钥。
- 不允许缺失密钥时降级运行。
- 使用常量时间比较。
- 不输出密钥、Grant 原文。
- 内部认证和用户 Grant 授权必须分别验证。

本阶段不宣称具备 HMAC、JWT 或 nonce 重放检测能力。

## 5. P01 Grant 适配

Python 只能提供必要的执行范围信息：

- execution_id
- conversation_id
- purpose

Grant 按既有安全传输方式携带。

Java 必须自行恢复 merchant_id、user_id，不信任 Python 提供的身份字段。

Java 重新检查：

- Grant 摘要及双键关系。
- 原始登录态。
- 用户及商家状态。
- 会话归属。
- execution_id 与 conversation_id 关联。
- execution_source。
- RUNNING 状态。
- Java deadline。
- requestId 和 purpose。

返回 Python 的信息遵循最小披露原则。

P01 拒绝或无法确认授权时，不得开始 Mock 执行。

具体 HTTP 路径和字段结构以现有冻结 API 契约为依据，不允许自行发明或改变。

## 6. Python 执行防重

部署限制：

- 单 Worker。
- 单进程。
- 单实例。
- 以 execution_id 作为本地防重主键。

状态：

RESERVED：已预留，等待 P01。

RUNNING：授权成功，正在执行。

TERMINAL：Python 已正常结束并发送终态事件。

ABANDONED：断流、取消或异常中止。

RELEASED：标记已安全释放。

状态规则：

- 首次请求创建 RESERVED。
- P01 明确拒绝后释放预留。
- P01 网络结果不确定时保留 RESERVED。
- P01 成功后进入 RUNNING。
- 正常完成后进入 TERMINAL。
- 断流、取消或执行异常后进入 ABANDONED。
- 不允许重复执行 TERMINAL 或 ABANDONED 任务。
- RELEASED 前必须确认不存在仍在运行的任务。

标记至少保留至 deadline 之后 30 秒。

不确定授权结果不得通过删除标记实现重试。

Java 只对真正创建的新执行派发一次任务。

幂等命中已有执行不得再次派发。

J01 不允许盲目自动重试。

本阶段不承诺多实例之间的分布式防重能力。

## 7. SSE 资源限制

| 项目 | 限制 |
|---|---:|
| 单个 SSE 帧 | 16 KiB |
| 单个 delta | 4 KiB |
| Mock 累计输出 | 64 KiB |
| 队列事件数 | 32 |
| 队列总大小 | 256 KiB |
| 下游持续阻塞预算 | 5 秒 |
| 取消及清理预算 | 5 秒 |
| deadline 后防重保留 | 至少 30 秒 |

全部大小限制按 UTF-8 字节计算。

队列必须有界。

队列满时执行背压，不允许静默丢弃业务事件。

持续阻塞超过预算时取消执行。

取消后释放 HTTP 连接、任务及队列。

无法确认任务终止时，不得宣称清理成功，也不得提前释放防重标记。

心跳使用 SSE 注释帧，不占用业务事件序号。

## 8. requestId 规则

V15-A execution request_id 是内部执行链路的权威关联标识。

必须贯穿：

- Java 执行创建。
- J01 请求。
- Python Agent。
- P01 请求。
- Python SSE 事件。
- Java 事件接收。
- Finish 持久化。

Python 不得重新生成执行 requestId。

HTTP 传输层 RequestIdFilter 生成的请求 ID 与执行 requestId 是不同概念，不得混用。

如现有过滤器会覆盖传入 ID，应采用独立的执行关联字段。

## 9. 确定性 Mock 规则

Mock Agent：

- 不调用千问。
- 不调用其他模型。
- 不执行真实业务工具。
- 不访问 MySQL。
- 不访问用户 Redis Grant。
- 不伪造 Token 用量。
- 不伪造来源。
- 不自行修改执行状态。

相同输入和配置应产生可预测的模拟结果。

## 10. 数据库及环境安全

测试只允许使用：

- MySQL：shop_pilot_auth_test
- Redis：DB 15

不得连接或修改真实业务库 shop_pilot。

V15-B 不新增数据库迁移。

V001、V002 保持不变。

真实业务数据库必须等待 V15 全部开发完成、整体验收通过，并获得负责人单独授权后才能迁移。

## 11. 测试验收

必须包含：

- 双向内部认证测试。
- P01 Grant 身份恢复测试。
- 跨用户、跨商家、跨会话拒绝测试。
- Redis 故障拒绝测试。
- 相同 execution_id 并发防重测试。
- Java-Python 真实 HTTP 通信。
- 真实 SSE 数据传输。
- UTF-8 中文及分块测试。
- 重复、乱序和非法事件测试。
- SSE 断流及取消测试。
- 队列满和背压测试。
- deadline 及迟到成功测试。
- Finish 事务回滚测试。
- 完整跨服务集成测试。
- MySQL、Redis 资源清理验证。

Mock HTTP Client 测试不能替代真实跨服务集成测试。

## 12. 明确不在本阶段范围内

- 千问模型接入。
- 真实大模型调用。
- 公开 V15/V16 HTTP 接口。
- 浏览器公开 SSE。
- 前端开发。
- RAG。
- 知识库检索。
- LangChain、LangGraph。
- 新增 V003 迁移。
- 修改 V001、V002。
- 修改 V15-A 已冻结的 Grant 和执行期限。

## 13. 完成标准

V15-B 完成必须同时满足：

1. Java-Python 内部认证成功。
2. Grant 授权闭环真实通过。
3. Python 确定性 Mock 正常执行。
4. 内部 SSE 真实通信成功。
5. Java 正确校验并持久化结果。
6. 失败、断流及超时路径安全收敛。
7. 所有普通测试通过。
8. 全部真实集成测试通过。
9. 数据安全检查通过。
10. 文档与实际实现一致。

本阶段完成后再进入真实模型接入阶段。

## V15-B Supplement v1.1 — Approved Contract Decisions

- 版本号：Supplement v1.1。
- 冻结日期：2026-11-11。
- 批准状态：负责人已正式批准并冻结。
- 适用范围：V15-B1～V15-B5 的内部通信、P01/Grant 适配、防重及 SSE 资源管理。
- 优先级：本补充条款与原 v1.0 存在冲突时，v1.1 补充条款优先；未涉及的 v1.0 条款继续有效。
- 历史保留：以上 v1.0 原文完整保留，不删除或改写历史记录。
- 保护边界：V15-A 冻结契约继续有效；本补充不授权代码开发、数据库迁移或真实业务库操作。

### 1. 阶段划分与开发范围

| 阶段 | 冻结范围 |
|---|---|
| V15-B1 | 内部认证、P01 和 Grant 适配，包含实际需要的 Python → Java P01 通信 |
| V15-B2 | 确定性 Mock Agent |
| V15-B3 | SSE 与资源管理 |
| V15-B4 | Java Finish 接入 |
| V15-B5 | 跨服务验收 |

V15-B 只开发内部通信，不开发公开 HTTP 业务接口。Mock 为确定性 Mock，不调用任何模型。B1 不得为测试新增生产 HTTP 路由。

### 2. B1 的 purpose 范围

B1 的 P01 只支持 CHAT。INDEX 和未知 purpose 必须明确拒绝，不自动改写为 CHAT，不进入 Mock 执行。

### 3. P01 请求接口、字段与请求头

接口沿用 POST /internal/v1/agent/context。

请求头沿用：

- Content-Type: application/json。
- X-Service-Key：Python → Java 服务认证凭据。
- X-Execution-Grant：原始执行 Grant。
- X-Request-ID：原执行记录 request_id。

请求体沿用 purpose、execution_id、conversation_id。不得新增 merchant_id、user_id 作为可信授权输入，不信任 Python 请求体中的身份字段。

### 4. 服务端可信身份恢复与完整授权校验

Java 必须从经过验证的服务端 Grant 上下文恢复 merchant_id、user_id，完整复用 ExecutionGrantService 的 V15-A 安全规则，不得通过仅解析授权记录绕过完整校验。

必须核验：

- Python → Java 服务身份。
- 原始 Grant 的 SHA-256 摘要、双 Redis Key 及绑定关系。
- 原登录态有效性、当前用户与商家状态及权限。
- 用户、商家、会话和执行记录的归属及关联。
- execution_source = CHAT_API。
- status = RUNNING。
- Java 权威 deadline。
- purpose 与允许动作的授权范围。
- requestId 与 Grant 上下文及执行记录的一致性。

不得向 Python 暴露 StoredGrant 或登录快照；不得绕过既有双键、原登录态、权限、执行状态及撤销校验。

### 5. 双向服务认证与启动检查

两个方向分别使用：

- PYTHON_TO_JAVA_SERVICE_KEY。
- JAVA_TO_PYTHON_SERVICE_KEY。

两个密钥必须独立且非空。任一密钥缺失、为空或两者相同时，Java 和 Python 均必须启动失败。

禁止默认密钥、认证降级及日志输出密钥；内部服务认证不能替代用户 Grant 授权。常量时间比较等未被本补充修改的 v1.0 认证要求继续有效。

### 6. 执行 requestId 的传递与采用

agent_execution.request_id 是执行链路的权威 requestId。Python 必须原样传递给 P01，不得重新生成。

Java 必须验证请求中的 X-Request-ID 与数据库执行记录完全一致，并与 Grant 上下文绑定。只有全部服务身份、Grant、登录态、归属及执行状态检查成功后，才允许采用已验证的内部 requestId。

HTTP 层临时生成的追踪 ID 不得替代执行 requestId。传输层临时 ID 与执行 ID 的职责区分，不构成新增请求字段或数据库字段的授权。

### 7. Grant 生成、存储与生命周期不变

继续复用 V15-A：32 字节随机 Grant、SHA-256 摘要、双 Redis Key、210 秒 TTL，不续期。

每次使用继续重新检查原登录态、权限和执行状态。不得修改既有 Grant 生成、授权、撤销及生命周期规则；Grant TTL 不延长 Java 执行 deadline。

### 8. P01 响应白名单与敏感信息保护

沿用既有响应信封，P01 响应 data 严格限制为以下 13 个业务字段：

1. purpose。
2. merchant_id。
3. user_id。
4. execution_id。
5. conversation_id。
6. requestId。
7. question。
8. allowed_actions。
9. deadline_at。
10. grant_expires_at。
11. server_time。
12. time_policy。
13. statistics_policy。

未确认的 time_policy、statistics_policy 为 null，不填充未经批准的策略。

禁止返回原始 Grant、登录 Token、登录快照、Redis Key、服务认证密钥、内部密码或其他敏感信息。

### 9. question 的持久化来源与执行关联

question 必须来自当前 execution 对应的已持久化 USER 消息，并在已验证的商家、会话和 execution 范围内读取。

不得直接读取缺少当前 execution 关联保证的最新会话消息，不得以 Python 自报内容替代已持久化 USER 消息。

### 10. Python 防重状态机

冻结状态为 RESERVED、RUNNING、TERMINAL、ABANDONED、RELEASED，以 execution_id 作为本地防重主键。

首次执行必须原子预留为 RESERVED；重复执行不得启动第二个执行 Worker。P01 成功后才能进入 RUNNING，不得在授权确认前开始执行。

### 11. P01 拒绝与网络结果不确定

P01 明确拒绝且确认未启动执行时，允许释放预留；释放前仍须确认相关任务、连接、队列已经终止。

P01 网络结果不确定时保持 RESERVED，至少保留至本地预留时刻后 210 秒，不自动重试，不得通过删除标记实现重试。

### 12. TERMINAL 与 ABANDONED 的归类

正常完成并完整发送 done，或完整发送 error + done，属于 TERMINAL。

因断流、取消或异常而未完整发送 done 的，属于 ABANDONED。done 仅生成或入队，不等于已经完整发送。

不得仅因产生 error 就将已完整发送 error + done 的执行归为 ABANDONED。

### 13. 终止标记保留期限与释放条件

TERMINAL 和 ABANDONED 的最早释放时间取以下两者的较晚者：

- deadline_at + 30 秒。
- grant_expires_at。

即 release_not_before = max(deadline_at + 30 秒, grant_expires_at)。

达到时间下限后，还必须确认所有任务、连接、队列已经终止，才允许进入 RELEASED。无法确认资源终止时不得释放，也不得宣称清理成功。

本条细化并优先于 v1.0 中仅描述 deadline 后至少保留 30 秒的规则；P01 网络结果不确定时的 RESERVED 保留规则按第 11 条执行。

### 14. 时钟权威与本地持续时间

Python 使用 monotonic 时钟计算本地持续时间，包括本地保留、背压及清理预算；不得依赖本地墙上时钟跳变计算持续时间。

Java Clock 仍是业务授权期限的权威时钟。Python 本地计时不延长 Grant 或 Java 执行 deadline，不替代 Java 的授权和终态裁决。

### 15. SSE 与 Mock 资源限制

| 项目 | 冻结上限或预算 |
|---|---:|
| 单个完整 SSE 帧 | 16 KiB |
| 单个 delta 文本 | 4 KiB UTF-8 |
| Mock 累计文本 | 64 KiB UTF-8 |
| 队列待发送事件数 | 32 |
| 队列待发送字节数 | 256 KiB |
| 持续背压 | 5 秒 |
| 取消清理 | 5 秒 |

KiB 按 1024 字节计算。完整帧限制包含编码后的事件封装与帧分隔符；delta 和 Mock 累计限制按文本的 UTF-8 字节计算。

队列事件数与待发送字节数限制必须同时执行，不能只限制其中一个。不得静默丢弃业务事件；清理预算到期不能代替资源终止确认。

### 16. 背压与正常等待的区分

正常等待下一事件、正常心跳间隔不得误判为背压。持续背压预算针对存在待发送内容时的持续发送或入队阻塞，不是等待下一事件的空闲超时。

心跳沿用 SSE 注释帧，不占业务事件序号，不延长硬截止时间。

### 17. 尚未冻结的全局容量

全局并发上限、注册表容量、全局缓冲容量尚未冻结，必须在 B2/B3 开发前另行由负责人确认。

不得自行确定数值或将单队列限制当成全局容量已经获批。

### 18. 进程重启与授权重放边界

沿用 v1.0 的单 Worker、单进程、单实例部署限制。不承诺跨进程重启恰好一次，不自动重放旧 Grant，也不以重启作为重新执行旧授权的依据。

## V15-B Supplement v1.2 — Execution Admission and Resource Ownership

- 版本：v1.2。
- 冻结日期：2026-11-11。
- 批准状态：负责人已正式批准容量、资源所有权及本轮修正后的错误处理规则。
- 适用范围：V15-B2 执行核心、准入、防重和本地资源管理，以及 V15-B3 的 SSE 传输与资源交接。
- 优先级：本章对准入和资源所有权的补充、细化优先于 v1.0/v1.1 的相关历史表述；其余原契约继续有效。
- 历史保留：以上 v1.0 和 Supplement v1.1 原文完整保留。v1.1 第 17 条中待确认的全局容量，由本章正式冻结。
- 保护边界：Java Clock 的 180 秒执行 deadline、210 秒 Grant TTL、五状态防重、P01/J01 请求响应结构及 B1～B5 阶段边界不变，不扩大 AGENT_UNAVAILABLE 的既有语义。

### 1. 部署约束与容量

Python 首版仅支持单 Worker、单进程、单实例。

| 项目 | 冻结上限或预算 |
|---|---:|
| 全局同时活动执行名额 | 5 |
| 本地防重注册表条目 | 512 |
| 单执行队列事件数 | 32 |
| 单执行应用层待发送缓冲 | 256 KiB |
| 全局应用层待发送缓冲 | 1,280 KiB |
| 单个完整 SSE 帧 | 16 KiB |
| 单个 delta 文本 | 4 KiB UTF-8 |
| Mock 累计文本 | 64 KiB UTF-8 |
| 持续背压预算 | 5 秒 |
| 取消清理预算 | 5 秒 |

KiB 按 1024 字节计量。单执行事件数、单执行字节数与全局字节数限制必须同时满足。

Java MAX_TOOL_CALLS=5 是单次执行的工具调用上限，不是全局并发配置。Python 并发 5 是独立制定的首版准入限制；512 条注册表容量不代表 512 个并发执行名额。

本章不增加负载保证或吞吐量承诺，应用层缓冲上限不代表 Python 整个进程的内存上限。

### 2. 原子准入

使用单进程内同步机制，原子完成：

1. 检查 execution_id 是否已存在。
2. 只回收已经完全满足 RELEASED 条件的条目。
3. 检查活动执行名额容量。
4. 检查防重注册表容量。
5. 建立 RESERVED。
6. 记录执行名额归属。

同一 execution_id 的并发准入只能有一个成功。P01 等网络调用在注册表锁外执行。

准入失败不得创建后台任务、无界等待队列或部分注册表记录；不得通过删除仍受保护的条目恢复容量。

### 3. 执行名额所有权与归还

- RESERVED/RUNNING 存在活动任务或网络资源时持有名额。
- TERMINAL/ABANDONED 状态本身不自动释放活动名额。
- 只有任务、连接、队列及已计量应用层缓冲资源均确认终止或释放后，才允许归还名额。
- 名额归还必须精确、幂等，不允许重复归还。
- 归还活动名额不等于删除防重记录，两者分别遵守各自释放条件。
- 清理失败或清理不确定时，继续保留尚未安全归还的名额，不宣称资源已释放。
- P01 结果不确定，但全部活动网络资源已经安全终止、其他相关资源也已确认释放时，可以归还名额；RESERVED 防重记录仍须保留。

状态枚举不能单独代替执行名额归属和资源终止确认。

### 4. 防重保留期限与时间权威

沿用 RESERVED、RUNNING、TERMINAL、ABANDONED、RELEASED 五状态。

- P01 明确拒绝且确认未启动执行：资源安全清理后可以立即释放预留。
- P01 结果不确定：至少保留至首次预留后 210 秒，不刷新首次预留时刻，不自动重试。
- TERMINAL/ABANDONED：至少保留至 max(deadline_at + 30 秒, grant_expires_at)。
- 时间期限满足后，仍须确认全部相关资源已经终止，才允许删除条目。
- RUNNING 不得仅因保留计时到期而删除。
- 不允许通过提前淘汰受保护记录恢复容量。

Python 使用 monotonic 管理本地持续时间。Java Clock 仍是业务 deadline 的权威时间源，不使用 Python 未校准的墙上时钟独立裁决 Java 业务期限。

本地保留或清理计时不延长 180 秒执行 deadline，不改变 210 秒 Grant TTL，不续期或复活旧授权。

### 5. P01 发出前后的取消

1. 未发出 P01，且可以证明没有启动执行时，资源安全清理后可释放预留。
2. 已发出 P01 但结果未知，不得视为明确拒绝；取消网络请求不能证明 Java 未处理。
3. 未确认的授权结果保持 RESERVED 防重保护，不刷新首次预留时间。
4. 网络资源安全终止后，名额归还按第 3 条执行；防重记录继续按第 4 条保留。
5. 不自动重试不确定的 P01 请求，不自动重发 Grant 或重放旧授权。

P01 成功后的正常结束、完整 error+done、断流和取消继续按 v1.1 的 TERMINAL/ABANDONED 规则分类。Mock 核心返回或 done 入队不构成 done 发送完成。

### 6. 全局应用层缓冲计量

必须同时满足单执行队列事件数 <= 32、单执行待发送字节 <= 256 KiB、全局待发送字节 <= 1,280 KiB。

计入应用层待发送字节预算：

- 已入队尚未交接的完整事件帧。
- 已出队但仍占用应用层传输缓冲、尚未完成传输层交接的帧。
- TERMINAL/ABANDONED 后尚未释放的事件缓冲和队列。

不计入该预算：

- 已确认释放的帧。
- 独立保存的 question、P01 Context 等业务对象。
- HTTP 库和操作系统内部缓冲。

完整帧按最终编码后的 UTF-8 字节计量，包含事件封装和帧分隔符。delta 与 Mock 累计文本继续分别按 UTF-8 文本字节计量。

入队、容量检查和释放必须保持计数原子性，不得重复归还同一份容量。状态变为 TERMINAL/ABANDONED 不得自动扣除仍实际占用的字节。

该预算只限制约定的应用层缓冲，不构成整个 Python 进程的内存保证；独立业务对象和网络库、操作系统缓冲仍须在后续实际资源评估中核查。

### 7. 错误分类与 AGENT_UNAVAILABLE 冲突修正

| 场景 | 冻结处理 |
|---|---|
| 同 execution_id 在受保护期间重复派发 | 409 EXECUTION_ALREADY_RUNNING |
| 5 个活动执行名额已满 | 429 RATE_LIMITED |
| 512 条防重注册表已满 | 429 RATE_LIMITED |
| 持续背压超过预算 | 内部输出故障，停止正常生产、协作式取消、受控清理，不伪造正常完成 |
| 清理未确认 | 保留防重记录和仍持有的资源归属，不报告成功 |

AGENT_UNAVAILABLE 保持 API.md 的现有定义，仅用于 Python 服务不可达等已经明确适用的情况。不得因为 Python 内部缓冲占满或持续背压而自动使用该码，不扩大其使用范围。

持续不能入队，或存在待发送帧但下游无法完成交接，累计阻塞超过 5 秒时，停止正常事件生产并进入失败或取消流程。正常等待下一事件和正常 SSE 心跳不构成背压。

内部原因可以使用 BackpressureTimeout 等明确的代码层类型；该类型不是公开业务错误码，不得作为新增 error.code 对外发布。

不可恢复的内部输出故障优先评估既有 INTERNAL_ERROR，按第 8、9 条沿用原协议。B2 只实现内部错误分类，不创建 HTTP 生产路由；B3 按流前、流中、断连后的实际状态完成协议映射。

容量拒绝复用 API.md 全局错误集合中既有的 RATE_LIMITED，本章明确其活动名额和注册表触发条件，不增加业务错误码或修改 P01/J01 字段。

### 8. INTERNAL_ERROR 与既有协议格式核对

以下是对既有 API.md 的字段和允许值核对，不是新增协议：

- HTTP/JSON：第 4.1 节使用 code、message、data、timestamp、requestId 五字段信封；第 11 节已有 HTTP 500 INTERNAL_ERROR。流前按已有错误语义使用相应 HTTP 状态和信封，不以 HTTP 200 隐藏普通 JSON 错误。
- SSE error：第 10.1、10.2 节使用 requestId、execution_id、conversation_id、seq、timestamp 五个公共字段，加 code、message、retryable。第 11 节明确 SSE error.code 使用同一全局错误集合，该集合包含 INTERNAL_ERROR，因此现有 SSE error 允许使用该码。retryable 沿用可人工重试的既有语义，不触发自动重放。
- 内部 done：第 10.3 节使用五个公共字段、status、execution_result；不能套用公开 done 的字段集合。execution_result.error_code/error_message 在失败或部分失败时使用第 11 节稳定码和不超过 500 字符的脱敏提示，因此 error_code 允许 INTERNAL_ERROR。
- done 的 status 沿用既有 SUCCEEDED/PARTIAL/FAILED/INTERRUPTED 终态集合，不允许 RUNNING。失败或中断按既有规则选择终态，不伪造 SUCCEEDED 或 PARTIAL。
- 内部 done 不声明 assistant_message_id、persisted 或整轮 duration_ms；这些由 Java 持久化结果决定。不得擅自新增顶层字段、关联 Header 或事件类型。

API.md 第 11 节允许 INTERNAL_ERROR 用于 SSE 错误，不需要扩展 API.md。B3 仍须验证具体场景的字段、retryable、终态和实际发送行为；静态允许使用不代表已经完成协议实现或真实验收。

### 9. 流前、流中与断连处理

- 流前：按照冻结契约返回对应 HTTP/JSON 错误，保留所需执行定位和追踪字段。
- 流中且连接仍可写：遵循现有 error/done 规范，不修改已经提交的 HTTP 状态码，不在 SSE 中插入普通 JSON 错误页。
- 断连或无法发送：不承诺 error/done 必然送达，不把 EOF 当作成功，不把未发送完成的 done 视为已经发送。
- 完整 error+done 的终止序列结束后不再追加正常 delta；无法完成终止序列时沿用既有中断规则。
- Java 最终执行状态仍以 V15-A 持久化结果为准；内部传输交接确认不等于 Java 已提交，不得因后到的取消或清理失败覆盖已提交终态。

背压或取消流程不伪造正常完成、不伪造已成功发送的 done，也不提前释放仍被占用的资源。

### 10. 清理失败与进程关闭

清理未确认时，不报告成功，不自动删除受保护防重记录，不归还尚未确认安全释放的名额，保留后续按既有规则安全收敛的能力。

进程关闭按以下顺序执行：

1. 停止接受新执行。
2. 请求取消全部活动任务。
3. 所有任务共用最长 5 秒的整体清理等待预算，不逐个重复等待 5 秒。
4. 对确认终止的任务、连接、队列和缓冲，按归属规则精确、幂等释放。
5. 对未确认终止的资源记录脱敏诊断，不虚报清理成功或资源已释放。

取消清理预算到期不构成资源终止证明。诊断不得记录 Grant、服务密钥或完整 question。

进程重启不承诺恢复本地注册表或恰好一次执行，不自动重放旧执行或旧授权。

### 11. B2/B3 分工

| 阶段 | 负责范围 |
|---|---|
| B2 | 确定性 Mock 执行核心、原子准入、防重注册表、并发容量、本地取消与资源所有权、内部错误分类、自动化测试及内部测试接收器 |
| B3 | 正式 J01、SSE 编码与完整帧校验、真实传输和背压、心跳与断流、流前/流中错误映射、完整 done 的发送交接确认 |

Mock 核心生成结果或 done 入队，不等于 done 已发送完成。B2 不创建临时 JSON 版 J01，不提前宣称真实 SSE 已通过。

B1 的内部认证和 P01 适配、B4 的 Java Finish 接入、B5 的跨服务验收保持原边界；B2/B3 不绕过 Java 的执行状态及持久化权威。

### 12. 未验证的吞吐与资源边界

本章冻结准入上限与资源所有权规则，不作吞吐量、延迟或负载能力承诺。

512 条记录在保留期限内的占用、真实进程内存、独立业务对象大小、网络库及操作系统缓冲、真实发送背压和 5 秒整体清理能力，仍需后续授权的实现与测试验证。

本次仅完成契约文档同步，不运行测试或服务，不修改生产代码、依赖或其他冻结文档，不授权自动开始 B2 开发。
