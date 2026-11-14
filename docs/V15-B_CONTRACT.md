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

## V15-B Supplement v1.3 — J01 SSE Transport and Delivery Semantics

- 版本：v1.3。
- 冻结日期：2026-11-12。
- 状态：负责人已批准。
- 适用范围：V15-B3-2 及后续 Java SSE 接收实现。
- 优先级：v1.3 对覆盖事项优先于 v1.2/v1.1/v1.0；未覆盖事项继续适用原有冻结定义。
- 本补充不构成对 API.md 未经授权的修改，不改变已冻结的请求、响应和业务错误码。
- 历史保留：以上 v1.0/v1.1/v1.2 原文逐字节保留；本章仅在原文件末尾追加。
- 本轮仅同步契约，不授权自动开始 B3-2 生产代码开发。

### 1. 决策一：SSE seq 严格连续

正式冻结：

1. 每次 execution 独立使用业务事件 seq。
2. 第一条业务事件 seq=1。
3. 后续业务事件必须严格递增 1。
4. 重复序号视为协议错误。
5. 倒序视为协议错误。
6. 跳号视为协议错误。
7. 接收端不得自动补帧、重排或重放。
8. 心跳不参与业务 seq。
9. 内部 SSE seq 与数据库 message.seq_no 完全独立。

Python B3-1 已有连续编码能力。

Java 接收端在后续阶段实现严格校验。

错误发生后不得把不完整的流解释为执行成功。

不得擅自增加 SSE id 或 retry 协议字段。

### 2. 决策二：心跳与容量管理

正式冻结：

- 心跳间隔：15秒。
- 心跳采用既有 SSE 注释帧。
- 心跳不消耗业务 seq。
- 心跳不延长 Java deadline。
- 心跳不延长 Grant TTL。
- 心跳不刷新防重保留时间。

容量规则：

1. 使用现有 EventBufferManager。
2. 每个心跳占用一个事件槽。
3. 心跳按最终编码字节数计入单执行容量。
4. 同时计入全局字节预算。
5. 出队后尚未交接的心跳继续占用容量。
6. 确认交接或安全销毁后才允许归还容量。
7. 心跳不得使用无界旁路队列。
8. 缓冲已满时跳过本次心跳，不阻塞业务生产。
9. 不积攒过期心跳。
10. 下一周期重新尝试发送。

本轮只冻结行为，不修改缓冲代码。

正常等待下一个心跳不属于背压。

不得让心跳绕过单执行32事件、256 KiB和全局1,280 KiB的既有限制。

如果现有缓冲没有无等待、无副作用的容量尝试接口，B3-2 可以在保持 v1.2 原有语义的前提下设计最小适配。

不得通过取消正常 buffer.take() 等待来实现心跳，以免误触现有取消逻辑。

### 3. 决策三：SSE 本地发送交接确认

区分：

ENCODED：

SSE 帧已经完成协议编码。

HANDED_OFF：

完整 SSE 帧已通过实际 ASGI send 调用完成本地交接，且在确认点之前未观察到断连。

PERSISTED：

Java 后续完成最终持久化。

正式冻结：

1. 编码成功不代表发送成功。
2. 入队成功不代表发送成功。
3. 从队列取出不代表发送成功。
4. 只有满足 HANDED_OFF 条件，才允许将帧标记为本地交接完成。
5. 在途帧在确认前继续占用缓冲资源。
6. 交接确认必须绑定正确的执行、事件和发送任务。
7. ack 必须精确且幂等。
8. ASGI send 返回不能证明远端 Java 已经收到。
9. ASGI send 返回不能证明 Java 已经完成持久化。
10. 不承诺网络上的端到端恰好一次送达。

特别注意：

当前 ASGI/Uvicorn 环境存在断连后 send 可能返回而不抛异常的情况。

因此不能仅依据“send 没抛异常”就宣称端到端交付成功。

必须结合连接状态和断连观察建立本地确认边界。

本地确认与真实远端确认之间的限制必须写明。

### 4. 决策四：连续背压预算

沿用 v1.2 冻结的5秒预算。

正式补充：

1. 使用 monotonic 计时。
2. 入队等待、发送等待属于同一段持续停滞时，不允许因为阶段切换重新获得完整5秒。
3. 虚假唤醒不能刷新计时。
4. 只有实际取得交接进展，才能结束当前连续阻塞区间。
5. 正常等待下一个业务事件不属于背压。
6. 正常等待心跳不属于背压。
7. 超过5秒时停止正常事件生产。
8. 请求协作式取消。
9. 进入受控资源清理。
10. 不自动伪造 error/done 已发送。
11. 缓冲已经关闭时不得继续向其中追加终止事件。
12. 超时不自动使用 AGENT_UNAVAILABLE。

背压超时属于内部输出故障。

使用 v1.2 已明确的 INTERNAL_ERROR 适用规则。

不得新增公开业务错误码。

### 5. 决策五：retryable

正式冻结：

retryable 表示：

**是否允许用户在后续人工发起新的执行。**

它不代表：

- 自动重试当前请求。
- 重用旧 execution_id。
- 重放旧 Grant。
- 重新使用不确定的执行授权。
- 重新启动仍处于防重保护期的任务。

首版采取保守策略。

默认：

retryable=false。

以下情况均不得自动设置为 true：

- 参数校验失败。
- 身份认证失败。
- Grant 无效。
- 权限校验失败。
- deadline 已过。
- 内部协议错误。
- 内部 Mock 异常。
- 背压超时。
- done 交接不确定。

如果将来需要针对具体可恢复故障允许人工新执行，必须依据既有 API 契约单独确认，不得依据 HTTP 状态码笼统推断。

不得修改 v1.2 的业务错误码定义。

### 6. 决策六：P01 失败及不确定结果

正式冻结：

#### 1. P01 明确拒绝

在响应已经通过生产 P01Client 的必要验证、能够确认 Java 明确拒绝时：

- 保留既有 HTTP 状态及业务错误码语义。
- 不改写为其他错误类别。
- 按已有条件安全释放 RESERVED 和资源。
- 不启动 Mock Worker。

#### 2. AUTH_STATE_UNAVAILABLE

必须保留已有 HTTP/code 语义。

不得将其错误包装成普通 Grant 无效或 Python 服务不可达。

#### 3. P01 结果不确定

包括：

- 网络超时。
- 连接中断。
- 响应丢失。
- 响应协议畸形。
- 生产 P01Client 定义的其他不确定异常。

规则：

1. 保持 RESERVED 防重记录。
2. 不自动重试。
3. 不重新发送旧 Grant。
4. 不刷新首次预留时间。
5. 至少保留到首次预留后210秒。
6. 网络任务或连接未确认终止时，继续保留对应活动资源所有权。
7. 资源确认终止后，允许归还活动名额，但不能提前删除受保护记录。
8. 不把不确定结果误当成 Java 明确拒绝。
9. 不把 Java P01 网络异常直接认定为 Python 服务不可达。

#### 4. HTTP 映射边界

必须核对 API.md 现有全局错误码及 J01 定义。

不得创造新业务码。

若对某个不确定故障无法从现有冻结 API 确定唯一 HTTP/code 映射，应明确列出未决项，供 B3-2 实现前确认。

不得自行扩大 AGENT_UNAVAILABLE 的定义。

不得把尚未批准的映射描述为已经冻结。

### 7. 决策七：done、断连与终止竞争

正式冻结：

1. 完整 done 编码成功不等于发送完成。
2. done 入队不等于发送完成。
3. done 出队不等于发送完成。
4. 只有完成符合本章第 3 节定义的 HANDED_OFF 本地确认，才允许 Python 将执行标记为 TERMINAL。
5. done 交接失败或无法确认时，不得进入 TERMINAL。
6. 断连通知在本地交接确认前被观察到时，本次交接不得确认成功。
7. 无法确认完成的执行进入 ABANDONED 收敛路径。
8. 断连后停止正常生产并请求协作取消。
9. 无法写入连接时，不保证 error/done 一定送达。
10. EOF 不代表成功。
11. 连接关闭或 HTTP 流结束不等于 Java Finish 成功。
12. 任务、连接、队列、在途帧未确认终止时不得提前释放活动名额。
13. 防重记录继续按照 v1.2 保留。
14. 已经完成有效本地交接确认的事件，不因后续才观察到的断连而自动改写既有确认；但这不构成远端收到的证据。

必须定义并核对 done send、断连观察、ack、TERMINAL 状态变更之间的顺序和竞争处理要求。

不得通过人为延长业务 deadline 来完成清理。

进程关闭仍受全部任务共用5秒等待预算约束。

### 8. HTTP 200 之前的严格前置验证

补充 B3-2 的实现边界：

以下检查必须在成功 SSE 响应提交之前完成：

- Java → Python 服务身份认证。
- 必需 Header 及请求媒体类型校验。
- 严格 J01 请求 Schema。
- execution_id 原子防重及容量准入。
- P01 可信授权检查。
- J01 与 P01 的执行、会话、用户、商家、requestId、question及deadline绑定校验。
- 必要的期限及输出资源就绪检查。

P01 网络调用必须在注册表锁外。

不得将 P01 放入会导致 HTTP 200 提前提交的惰性流生成器内。

输入字段保持 API.md 冻结的 J01 原有结构。

不得添加未批准的新请求字段。

history 和 resolved_context 的来源信任边界沿用现有契约。

Python 不得因为当前 Mock 不使用这些字段，就擅自缩小 J01 已冻结的合法输入范围。

默认 FastAPI 422 错误体不得替代冻结的 HTTP/JSON 错误信封。

### 9. B3-2 实现与后续阶段边界

本补充契约仅定义后续实现规则。

B3-2 负责：

- J01 正式内部路由。
- HTTP 200 前置验证。
- SSEEncoder 与 EventBuffer 接入。
- 真实 ASGI SSE 发送。
- 心跳调度。
- 真实发送背压。
- 断连与取消。
- 本地交接确认。
- 完整 done 终止处理。

后续阶段负责：

- Java 真实 SSE 接收与跨服务联调。
- Java 最终 Finish。
- Java 对外流式响应。
- LangGraph 与真实经营工具。
- 真实模型与端到端验收。

不得提前将 B3-2 定义为整个 V15 已完成。

### 10. 必须保留的限制

- Java业务 deadline：180秒。
- Grant TTL：210秒。
- 5个活动执行名额。
- 512条防重记录。
- 单执行32个事件。
- 单执行256 KiB缓冲。
- 全局1,280 KiB缓冲。
- 16 KiB完整SSE帧。
- 4 KiB单次delta。
- 64 KiB Mock累计delta。
- 5秒连续背压。
- 全部任务共用5秒关闭清理等待预算。
- 单Worker、单进程、单实例。
- 无自动重放不确定P01。
- 无自动刷新Grant。
- 无真实模型调用。
- 无虚假经营数据或来源。

本轮不得改变上述既有参数。

### 11. 与现有 API 的兼容性及未决映射

本章细化 API.md 第 7 节 J01、第 10 节 SSE 和第 11 节错误码的传输行为，不增加公开接口、SSE 事件类型或请求响应字段。内部与公开 SSE 的序号仍按各自连接独立管理，Java 重排公开 seq 的原有职责不变。

HTTP/JSON 错误继续使用 code、message、data、timestamp、requestId 五字段信封；流已提交后不能修改 HTTP 状态或追加普通 JSON 错误页。内部 done 继续使用五个公共关联字段、status、execution_result，不加入 Java 才能确认的 persisted、assistant_message_id 或整轮 duration_ms。

retryable 的默认 false 是首版故障处理策略；error 事件仍须显式携带布尔字段。现有 API 的具体故障示例不授权按整个 HTTP 状态类别自动设置 true；本章不改写既有示例或业务错误语义，后续具体可恢复故障仍按第 5 节单独确认。

以下场景的 RESERVED 保留、禁止重试和资源所有权规则已经冻结，但现有 API 未对其 J01 建流前 HTTP/code 组合给出唯一明确映射。本章不选择候选状态码或错误码，须在 B3-2 实现相应分支前由负责人确认：

| P01 不确定故障 | 尚未冻结的具体映射 |
|---|---|
| 网络超时 | J01 建流前 HTTP 状态及业务 code 的唯一组合 |
| 连接失败、连接中断或响应丢失 | J01 建流前 HTTP 状态及业务 code 的唯一组合 |
| 畸形响应、响应绑定/Schema 无法验证，或其他 P01ProtocolError | J01 建流前 HTTP 状态及业务 code 的唯一组合 |
| 生产 P01Client 定义的其他不确定异常 | 按实际故障逐项确认，不推定为明确拒绝 |

上述未决项不改变明确拒绝及 AUTH_STATE_UNAVAILABLE 的既有处理，不扩大 AGENT_UNAVAILABLE，也不授权新增公开业务错误码。不得将尚未批准的映射表述为已经冻结。

### 12. 实现与验收边界

本次只完成契约文档追加，不修改生产代码、测试、依赖或其他文档，不运行测试、构建或服务，不连接 MySQL、Redis、Milvus，不执行迁移、模型调用或 Git 写操作。

本地确认点与断连观察的串行化、done send → 本地 HANDED_OFF/对应 ack → TERMINAL 的实际顺序与竞争处理、心跳无等待容量尝试、跨阶段连续背压计时、取消后的资源终止确认，必须由 B3-2 实现并验证。本章不将现有纯编码器、内部缓冲或模拟 ack 视为真实传输验收。

真实 ASGI 发送、网络分块、断流、持续背压、资源回收和整体 5 秒关闭能力仍待授权测试；Java SSE 接收、Finish 及完整跨服务验收按后续阶段执行。文档冻结通过不代表 B3-2 代码、网络测试或整个 V15 已通过。

## V15-B Supplement v1.4 — P01 Failure Mapping and Pre-Stream Error Semantics

- 版本：v1.4。
- 冻结日期：2026-11-12。
- 状态：负责人已批准十二项错误处理决策，并单独确认本章的 requestId 来源规则。
- 适用范围：J01 在 HTTP 200 SSE 响应提交前发生的 P01 失败、HTTP 错误追踪、取消和本地资源清理。
- 优先级：本章对所覆盖事项优先于 v1.3/v1.2/v1.1/v1.0；未覆盖事项继续适用原有冻结规则。v1.3 第 6、11 节中 P01 不确定结果的建流前 HTTP/code 未决项，按本章明确的分类映射执行。
- 历史保留：以上 v1.0～v1.3 原文逐字节保留，本章仅在文件末尾追加。
- 保护边界：本章不新增业务错误码、Header、请求字段或数据库字段，不修改 API.md；第 3 节明确负责人已批准的 J01 建流前本地错误追踪例外，不改变执行身份规则。
- 授权边界：本次仅同步契约，不开始 B3-2 生产代码开发，不构成代码、真实 HTTP/SSE 或跨服务验收通过。

### 1. P01 分类与建流前 HTTP/code

| P01 结果 | J01 建流前 HTTP | J01 code | 处理 |
|---|---|---|---|
| P01Rejected：已通过全部必要验证的明确拒绝 | 保留原 HTTP | 保留原 code | 不启动 Worker，按资源条件安全释放预留 |
| P01Uncertain：网络结果不确定，不含其子类 P01ProtocolError | 500 | INTERNAL_ERROR | 不启动 Worker，保留 RESERVED 和首次预留后的 210 秒保护 |
| P01ProtocolError：响应无法通过协议或绑定验证 | 502 | UPSTREAM_PROTOCOL_ERROR | 不启动 Worker，保留 RESERVED 和首次预留后的 210 秒保护 |

协议异常须先于其父类 P01Uncertain 识别，不能因继承关系将 P01ProtocolError 统一映射为 500。

ConnectError、ConnectTimeout、WriteError、WriteTimeout、ReadError、ReadTimeout、RemoteProtocolError 等，经生产 P01Client 归类为 P01Uncertain 时，按本章网络不确定结果映射。RemoteProtocolError 属于 HTTPX RequestError 路径，不能只因名称包含 Protocol 就将其当作已收到且无法验证的响应。

非法 JSON、成功或错误信封 Schema 不合法、媒体类型不符、未知 HTTP 状态、非预期 2xx/3xx、未知业务错误码、HTTP/code 错配以及响应绑定或 requestId 校验失败，按生产 P01Client 的 P01ProtocolError 分类处理。

不得将所有异常都称为网络错误。CancelledError、初始化或客户端生命周期错误、资源清理失败继续区分处理；不将其伪造为 Java 明确拒绝。未知本地内部故障沿用 API.md 已有内部错误规则，不新增业务错误码。

### 2. 明确拒绝的十三种合法配对

只有 HTTP 状态、合法 JSON、严格错误信封、对应业务错误码以及合法且头体一致的 requestId 全部通过生产 P01Client 校验，才能认定为 P01Rejected。

| HTTP | code |
|---|---|
| 400 | PARAM_INVALID |
| 401 | SERVICE_AUTH_FAILED |
| 403 | EXECUTION_GRANT_INVALID |
| 403 | EXECUTION_SCOPE_DENIED |
| 403 | ACCOUNT_DISABLED |
| 404 | RESOURCE_NOT_FOUND |
| 405 | METHOD_NOT_ALLOWED |
| 406 | NOT_ACCEPTABLE |
| 413 | FILE_TOO_LARGE |
| 415 | REQUEST_MEDIA_TYPE_UNSUPPORTED |
| 500 | INTERNAL_ERROR |
| 503 | AUTH_STATE_UNAVAILABLE |
| 503 | DATA_SERVICE_UNAVAILABLE |

不得扩大白名单或根据错误码名称推断 HTTP 状态。404、413 同样必须通过全部信封和 requestId 验证；HTML、代理错误页不构成可信拒绝。其他不可信响应进入 P01ProtocolError，不得调用明确拒绝的释放路径。

可信拒绝保留原 HTTP、code 和 Java 返回的错误 requestId；不要求该错误追踪 ID 等于 execution.request_id。已识别的 AUTH_STATE_UNAVAILABLE 不改写为 Grant 无效、Python 不可达或普通内部故障。

AGENT_UNAVAILABLE 继续只按现有 API 用于 Python 服务不可达等已明确适用的情况，不用于 Python 调 Java P01 的网络故障。DATA_SERVICE_UNAVAILABLE 不能由普通 HTTP 连接失败推断，AUTH_STATE_UNAVAILABLE 不能由超时或不可信响应推断；合法 Java 明确拒绝中的这两个码仍按原 HTTP/code 保留。

HTTPX 阶段超时不等于 Java 的 180 秒执行 deadline 已耗尽，不得仅凭 ConnectTimeout 或 ReadTimeout 改用 AGENT_TIMEOUT。

### 3. J01 错误追踪 ID 与执行 requestId

必须分别管理 HTTP 错误追踪 ID 和 agent_execution.request_id；错误追踪 ID 不证明身份、Grant 有效性、资源归属或 Java 已接受执行。

| 场景 | J01 建流前错误信封 requestId 来源 |
|---|---|
| 已取得可信 P01Rejected | 保留通过校验的 Java 错误 requestId |
| P01 未取得可信结果，包括网络不确定和协议异常 | 由 Python 为该 J01 请求生成仅用于 HTTP 错误追踪的 UUID |
| J01 发生本地故障且没有可信 P01 拒绝结果 | 由 Python 为该 J01 请求生成仅用于 HTTP 错误追踪的 UUID |
| 可信 P01 拒绝后又发生本地清理失败 | 仍保留原 Java 错误 requestId，清理失败按第 5 节独立记录 |

Python 生成的临时追踪 UUID 使用现有规范 UUID 表达；同一错误响应的 X-Request-ID、五字段信封 requestId 和该次错误追踪日志保持一致。不直接使用不可信响应中的 ID，也不因传入 Header 格式合法就认定执行绑定可信。

原 execution.request_id 始终保留，并原样传给 P01。只有完整授权及绑定校验成功后，才允许将该原值作为已验证的执行关联 ID 用于执行及 SSE；临时追踪 UUID 不得发送为 P01 的执行 requestId，不得替换 SSE 的执行关联字段，不得写回或覆盖 agent_execution.request_id。

Java 依据其已持有的调用和执行上下文关联 J01 错误，不能将错误信封中的临时 ID 当作新的执行身份或重新派发许可。

本节是对 API.md 第 3.1、4.1 节及旧补充条款中 Java 生成、内部透传描述的明确补充：仅在本章覆盖的 J01 建流前错误中，允许 Python 生成独立 HTTP 错误追踪 UUID。未改变 Java 的执行 ID 来源、P01 请求原样传递或成功执行/SSE 的绑定规则，不新增关联字段或 Header。

### 4. RESERVED、取消阶段与禁止重放

P01 结果不确定时，保持 RESERVED，至少保留至首次预留时刻后 210 秒。使用 monotonic 计算本地持续时间，不刷新首次预留时刻，不缩短保护期限，不通过删除标记、重启或更换错误响应恢复旧授权。

- 禁止自动重试 P01。
- 禁止重放旧 Grant 或自动重派旧 execution_id。
- P01 未成功验证前，不启动 Worker 或正常输出接收器。
- 未发出 P01，且能够证明 Java 未收到请求、没有启动执行时，资源安全清理后允许释放预留。
- 已开始发送 P01 但结果未知时，取消不是明确拒绝；保留 RESERVED 和至少 210 秒保护，不把 Task.cancel() 当作 Java 未处理请求的证据。
- P01 成功后的取消、ABANDONED 保留与终态规则继续按 v1.2/v1.3 执行，不能将已授权执行改套未发出 P01 的释放条件。

HTTP 错误响应本身不改变防重保留条件。相同 execution_id 在保护期限或资源条件未满足时仍不能准入；安全释放后注册表技术上能够建立新预留，也不构成重放旧 Grant 的业务许可。

### 5. 原始可信拒绝与本地清理失败分别保存

Java 已明确拒绝后，本地清理异常不得覆盖已经验证的原始拒绝结果。

1. 分别保留可信拒绝所需的最小 HTTP/code/错误 requestId 元数据，以及本地清理是否确认、仍持有的资源归属和脱敏诊断。
2. 对外仍保留原始可信拒绝的 HTTP/code；错误 requestId 按第 3 节保留 Java 原值。
3. 清理失败独立记录，不为了保留原拒绝而吞掉资源未终止这一事实，也不为了报告清理失败而丢失原始拒绝语义。
4. 未确认终止的任务、P01 请求、连接、队列和已计量缓冲继续保留所有权，不提前归还活动名额，不删除受保护记录。
5. 只有相关资源确认终止后，才允许按原有规则精确、幂等归还名额；归还名额与删除防重记录分别判断。
6. P01 结果不确定且同时发生清理失败时，不得因此转为可信拒绝、刷新首次预留时间或缩短 210 秒保护。
7. 不通过保存原始响应、请求头、Grant、服务密钥、完整 question 或带敏感内容的异常链来保留错误事实；使用最小脱敏元数据。

返回合法 HTTP 错误不代表资源已释放。清理超时、发出取消请求或应用关闭的 5 秒等待预算耗尽，都不是资源实际终止证明。

全部任务继续共用最长 5 秒关闭等待预算。未确认资源按既有所有权规则保留，记录脱敏诊断，不虚报成功；后到清理失败不能覆盖 Java 已提交终态。

### 6. 五字段 HTTP 错误信封与 SSE 边界

J01 建流前错误使用真实非 200 HTTP 状态、Content-Type: application/json，以及 code、message、data、timestamp、requestId 五字段信封。响应 Header 和信封的 requestId 按第 3 节一致生成或保留。

不向 HTTP JSON 错误信封新增 retryable 字段，不透传不安全的 P01 message/data、原始响应或异常堆栈，不声明 Java 持久化已成功。data 继续遵守既有 API 允许的错误数据规则，本章不扩展其业务字段。

HTTP 200 SSE 提交前失败，不发送 SSE error、done、status 或心跳，不通过提交成功流掩盖前置失败。连接已断开或应用关闭导致无法响应时，不承诺 JSON 错误或任何终帧必然送达，不伪造发送成功。

retryable 继续按 v1.3 默认 false，仅表示后续是否允许人工创建新的执行；不表示自动重试 P01、复用旧 execution_id、重放 Grant、延长 deadline 或提前释放 RESERVED。流内 error 的显式 retryable 字段及 error/done 规则仍适用 v1.3，本章不改变已经建流后的协议。

Python 的错误返回、Mock 计算完成或 HTTP 连接结束均不等于 Java Finish 已提交。Java 对外接口的错误映射与持久化收敛继续遵守原契约，不由本章替代。

### 7. 既有期限、容量及状态规则保持不变

本章不改变以下冻结规则：

- Java Clock 为业务期限权威，执行 deadline 为 started_at + 180 秒。
- Grant TTL 为 210 秒，不续期，不复活旧授权。
- RESERVED、RUNNING、TERMINAL、ABANDONED、RELEASED 五状态及资源所有权规则。
- 单 Worker、单进程、单实例；5 个活动名额，512 条防重注册表记录。
- 单执行最多 32 个事件、256 KiB 应用层缓冲，全局最多 1,280 KiB。
- 完整 SSE 帧 16 KiB，单次 delta 4 KiB UTF-8，Mock 累计文本 64 KiB UTF-8。
- 5 秒连续背压、全部任务共用的 5 秒关闭清理等待预算。
- v1.3 的连续 seq、15 秒心跳及计量、本地 HANDED_OFF 确认、在途帧占用和 done/断连竞争规则。
- TERMINAL/ABANDONED 至少保留到 max(deadline_at + 30 秒, grant_expires_at)，并等待资源确认结束。

不把应用层缓冲预算当作整个 Python 进程内存上限，不增加吞吐、负载或跨进程恰好一次承诺。

### 8. 实现与验收边界

本章冻结契约，不代表现有生产代码已经实现 J01 映射、本地 HTTP 错误追踪或复合清理失败的错误保留。后续 B3-2 须经单独开发指令授权，再接入并验证这些行为，不通过重复调用 P01 恢复已丢失的拒绝信息。

本次不修改 Java/Python 源码、测试、API.md、其他文档、配置、依赖或锁文件，不运行测试、构建或服务，不连接 MySQL/Redis/Milvus，不执行迁移或模型调用，不执行 Git add、commit、push。

v1.0～v1.3 历史内容、B1～B5 阶段边界和 Java 持久化权威保持不变。文档同步完成后停止，等待负责人审核，不自动进入 B3-2。

## V15-B Supplement v1.5 — Java Finish Failure Convergence

- 版本：v1.5。
- 冻结日期：2026-11-12。
- 负责人批准状态：已批准。
- 适用范围：V15-B4 的 Java Finish 失败收敛、中断原因、已验证部分回答持久化及对应验收。
- 历史保留：以上 v1.0～v1.4 原始字节内容完整保留，本章独立追加到文件末尾，不修改、删除或重写历史章节。
- 优先级：v1.5 仅在本章明确涉及的 Java Finish 失败收敛事项上补充或覆盖原有规则；未涉及事项继续适用 v1.0～v1.4 的冻结契约。
- 授权边界：本次仅追加契约，不授权自动开始 Java/Python 代码开发，不代表实现或测试验收通过。

### 1. 执行中断状态与错误码

正式冻结以下失败收敛映射：

| 场景 | execution.status | error_code |
|---|---|---|
| 执行期限耗尽 | INTERRUPTED | AGENT_TIMEOUT |
| 用户主动取消 | INTERRUPTED | AGENT_EXECUTION_FAILED |
| Python SSE 意外断流 | INTERRUPTED | AGENT_EXECUTION_FAILED |
| EOF 且不存在合法 done | INTERRUPTED | AGENT_EXECUTION_FAILED |
| 非超时执行流异常 | INTERRUPTED | AGENT_EXECUTION_FAILED |

INTERRUPTED 是执行生命周期状态，error_code 表示中断原因。以上使用现有状态和稳定错误码，不新增业务错误码，不自动重试，不重放旧 Grant。

用户主动取消必须有 Java 可信取消信号，不能仅凭 HTTP 客户端断开推断为用户主动取消。

P01 建流前失败继续遵守 v1.4 的 HTTP/code 和 requestId 规则，不得借失败收敛改写其映射；本节不改变已有 HTTP/SSE 错误协议。

收到合法 done 后走正常 Finish，并继续执行原有验证与期限规则，不使用异常中断收敛入口。

### 2. Java 内部受控失败收敛入口

允许后续新增 Java 内部 Service 能力，用于受控失败收敛。严格禁止：

- 新增 HTTP Controller 或公开 HTTP 接口。
- 允许 Python 直接调用，或将该方法暴露为外部可调用入口。
- 通过该入口提交 SUCCEEDED 或 PARTIAL 等成功终态。

允许的失败终态仅限现有 FAILED、INTERRUPTED 语义。PARTIAL ASSISTANT 是消息状态，不是该入口允许提交的 execution.status。

该入口不要求重新认证原登录态，但必须执行数据库归属与执行状态校验；数据库是执行归属的权威来源。该能力不替代 P01、Grant 或正常 Finish 的既有认证授权规则。

至少核对：

1. execution_id 存在。
2. execution 与 conversation 关联正确。
3. conversation、user、merchant 的归属关系一致。
4. execution_source 为 CHAT_API。
5. 当前状态满足失败收敛条件，正常情况下为 RUNNING。
6. 已有终态不得被覆盖。

不得信任 Python 自报的用户、商家、执行状态或其他归属信息来替代数据库核验。

### 3. 事务与锁规则

沿用现有 Finish 的 conversation → execution 锁顺序，不得引入反向加锁。失败收敛使用独立事务边界。

execution 终态更新与可选 PARTIAL ASSISTANT 消息必须原子提交，消息序号继续遵守既有会话事务规则；重复调用不得重复创建助手消息。

数据库提交结果不明时，先核实数据库实际状态，不得盲目重试插入，也不得把未确认提交声明为持久化成功。

Redis Grant 撤销在数据库终态提交后处理。Redis 撤销失败不能推翻或回滚已经提交的数据库终态。

不得因任务取消请求已经发出就认定资源已经终止。

### 4. 部分回答持久化

只允许保存 Java 已验证、已累积的部分回答。有效来源链路必须是：

Python delta → Java SSE 解码 → 身份及序号验证 → 事件验证 → Java Result Collector。

仅允许将 Java 已经接受并累积的有效 delta 内容作为 PARTIAL ASSISTANT 消息持久化，且必须遵守以下边界：

- 不直接信任 Python 未经 Java 验证的完整 answer。
- 不使用未经验证的 sources、tool_calls、经营数据或 Token 统计构造部分回答。
- 不允许空 ASSISTANT 消息。
- 没有有效 delta 时，只收敛 execution 状态。
- P01 建流前失败不插入空助手消息。
- 已验证的部分回答可以与 INTERRUPTED 执行状态同时存在。
- 后续非法帧不得被累积；失败时最多保存此前已经验证的内容。

不得新增数据库字段、表或迁移。如果现有持久化结构不支持上述原子性，必须报告阻塞，不得擅自修改数据库契约。

### 5. 幂等与资源安全

- 失败收敛必须幂等，不覆盖已提交终态。
- 不重复创建 PARTIAL ASSISTANT 消息。
- 不因清理失败提前释放资源，未确认终止时继续保留资源所有权。
- 不因 Redis 撤销失败回滚数据库终态。
- 不将取消请求等同于资源终止证明。
- 日志不得暴露 Grant、服务密钥、完整 question 或异常敏感信息。

### 6. 兼容性与版本优先级

v1.5 只补充 Java Finish 失败收敛规则，v1.0～v1.4 历史内容完整保留。仅在本次明确涉及的失败收敛事项上，本章补充或覆盖原有规则，不扩大为普通执行授权或成功结果提交入口。

不改变已有 API、数据库、时间、容量、SSE、deadline、Grant TTL 及 requestId 契约，不新增业务错误码：

- Java Clock 仍为业务期限权威，执行 deadline 保持 started_at + 180 秒。
- Grant 保持原有 210 秒 TTL、摘要双键和不续期规则。
- v1.4 的 P01 建流前 HTTP/code、HTTP 错误追踪 ID 与 execution.request_id 隔离规则继续有效。
- Python 五状态防重、5 个活动名额、512 条注册表、32 个事件、256 KiB 单执行和 1,280 KiB 全局缓冲保持不变。
- v1.3 的连续 seq、心跳、ENCODED/HANDED_OFF/PERSISTED 区分、done 交接及断连竞争规则继续有效。
- 既有 SSE 帧、delta、Mock 文本、背压和整体关闭清理预算保持不变。
- B1～B5 阶段边界和 Java 持久化权威保持不变，不自动重试或重放旧授权。

本章允许后续实现受控内部能力，不修改现有代码或迁移，也不将静态结构核对视为真实数据库事务验收。

### 7. 后续测试与验收要求

后续实现必须验证：

1. 执行超时映射为 INTERRUPTED + AGENT_TIMEOUT。
2. Java 可信用户取消映射为 INTERRUPTED + AGENT_EXECUTION_FAILED，不能仅凭 HTTP 客户端断开推断用户主动取消。
3. Python 异常断流映射为 INTERRUPTED + AGENT_EXECUTION_FAILED。
4. EOF 缺失合法 done 时映射为 INTERRUPTED + AGENT_EXECUTION_FAILED，不视为成功。
5. 合法 done 走正常 Finish，不进入异常中断收敛入口。
6. 数据库执行归属不匹配时不得收敛或写入消息。
7. execution_source 不匹配时不得收敛或写入消息。
8. 执行状态不是 RUNNING 时的安全处理。
9. 已提交终态不可覆盖。
10. 只有 Java 已验证 delta 可以形成部分回答，后续非法帧不得进入累积内容。
11. 空回答不创建 ASSISTANT 消息。
12. execution 终态与可选 PARTIAL 消息原子提交。
13. 重复失败收敛不重复插入助手消息。
14. Redis 撤销失败不影响已提交数据库终态。
15. 数据库提交结果不明时先安全核实，不盲目重试插入。
16. 保持 conversation → execution 锁顺序。
17. 清理失败时资源所有权继续保留，不提前释放。

以上是后续实现的验收要求，不表示本轮已经执行测试或完成 B4。文档同步完成后停止，等待负责人审核。

## V15-B Supplement v1.6 — B5 Input Limits and Pre-Creation Validation

- 版本：v1.6。
- 冻结日期：2026-11-14。
- 负责人批准状态：已正式批准方案 B。
- 适用范围：B5 新 question 的创建前校验、J01 JSON 请求实体限制，以及旧执行的上线兼容检查。
- 优先级：仅在本章明确涉及的输入限制事项上补充或覆盖 v1.0～v1.5 及 API.md 的相关历史描述；未涉及条款继续有效。对应 API 补充见 [API.md 第 17 节](API.md#17-v15-b5-输入契约补充冻结v015)。
- 历史保留：以上 v1.0～v1.5 原始字节完整保留；本章独立追加，不重写历史版本。
- 授权边界：本轮仅同步契约，不修改代码、配置、依赖或测试，不执行数据库预检、排空、恢复或上线，不代表运行时限制已经实现或验收通过。

### 1. 新 question 的严格 UTF-8 上限

最大长度正式冻结为 **16,384 UTF-8 bytes（16 KiB）**。Java StartExecutionCommand 参数校验必须在数据库事务和 execution 创建之前拒绝超限输入；AgentStreamRequestFactory 必须防御性复核，不能以该复核替代或延迟主校验。

按原始 question 的严格 UTF-8 实际字节数计算，不使用 Java String.length()、字符数或 JSON 转义后的字节数代替；不截断、trim、规范化、替换非法字符或修改原文。16,384 字节仅通过大小条件，16,385 字节即超限，其他既有参数规则继续有效。

新 question 超限沿用 **HTTP 400 / PARAM_INVALID** 和既有五字段 JSON 错误信封，并且：

1. 不创建 execution。
2. 不创建 USER 消息。
3. 不创建 Grant。
4. 不调用 Python J01。

API.md 第 6 节 V15 中“4000 字符仍待确认”的历史候选由本章与 API 第 17 节正式取代，不再与 16 KiB 并列生效；MEDIUMTEXT 容量也不再是新 question 的批准输入上限。本章不修改其他接口各自的输入限制或候选值。

### 2. 整个 J01 JSON 请求体上限

最大请求实体正式冻结为 **1,048,576 bytes（1 MiB）**，包括 question、history、resolved_context、其他冻结请求字段以及 JSON 结构和转义开销；J01 原有八字段结构不变，不新增协议字段。

必须以请求实体实际字节累计计量，不以字符数量、原始字段长度合计、Content-Length 声明或重新序列化估算代替。HTTP 分块封装不计为 JSON 实体内容；未知长度和分块请求同样受该实际字节上限约束。

Java 发送端在派发前核对编码实体大小；Python 接收端在无界完整缓冲及 JSON 解析之前完成有界限制。不得先无界读取 request.body()、解码整个超限正文或完整 JSON 解析后再拒绝。实际累计超过上限时停止继续累积和解析，不静默截断后继续执行。

1,048,576 字节仅通过大小条件，1,048,577 字节即超限；既有服务身份、Header、Schema、Grant、绑定和期限规则不变。

### 3. J01 超限错误与建流边界

核对 API.md 第 4.1 节、J01 及第 11 节：参数范围错误已有 **HTTP 400 / PARAM_INVALID**；因此 J01 请求实体超限沿用该配对，不发明新码，也不使用针对文件超限的 413 FILE_TOO_LARGE。

沿用 v1.4 的建流前规则：

- 返回 application/json 和 code、message、data、timestamp、requestId 五字段，data 为 null，不增加 retryable。
- 未取得可信 P01 拒绝时，使用 Python 为该 J01 请求生成的独立 HTTP 错误追踪 UUID，Header 与信封一致；原 execution.request_id 不替换、不写回、不改用临时 ID 调 P01。
- 保留既有认证及 Header 校验顺序，不以长度检查绕过认证；不调用 P01、不启动 Mock Worker，不提交 HTTP 200 SSE 或发送 status/error/done/心跳。
- 不回显正文、Grant、服务密钥或敏感异常；无法送达错误时不伪造已送达，未确认终止的资源继续保留所有权。

新 question 在 Start 被拒绝时没有数据库执行记录；J01 Body 被拒绝时 Java 可能已有执行记录，二者不得混淆。后者仅按既有建流前错误边界交由 B5-2 处理，本章不新增数据库收尾规则、FAILED 原因或 INTERRUPTED 原因，不授权 Python 修改 Java 数据库。

### 4. 旧 execution 兼容与排空前置条件

- 不修改已有 execution，不截断历史 question，不自动重派旧 execution，不刷新或重放旧 Grant，不改变 V14 历史语义。
- 新限制上线前，在另行授权的只读预检中定位关联 USER question 超过 16 KiB 的 RUNNING、精确 CHAT_API execution；按严格 UTF-8 字节判断，只保留必要 ID、大小、状态和 deadline，不输出完整原文。
- 优先排空：已派发旧执行遵循原有 deadline、正常 Finish、失败收敛及资源规则；不为排空增加派发。尚未派发旧执行不自动重派，过期后只按负责人授权的既有恢复流程处理。
- 核实数据库状态与活动任务、连接等资源；到期、取消请求已发出或本地连接关闭均不单独证明远端终止。不能确认排空时，不让受影响执行进入新派发路径，停止相关上线步骤并报告。
- 任何兼容例外须由负责人另行批准；不得自行绕过 1 MiB 限制、截断数据、改写状态或重新授权。Factory 对旧执行的拒绝不能宣称旧记录从未创建。
- 本轮不连接数据库，不执行清单检查、排空或恢复；文档冻结不代表这些上线前置条件已经满足。

### 5. 保持候选的其他预算

| 参数 | 当前候选，尚未批准冻结 |
|---|---|
| History Count | 20 条 |
| History Item Bytes | 32 KiB |
| History Total Bytes | 128 KiB |
| Connect Timeout | 3 秒 |
| Response Header Timeout | 10 秒 |
| Error Body Limit | 32 KiB |
| SSE Read Idle | 不单独设置 |
| 接收缓冲区 | 8 KiB |

不得把本次批准的 question 和请求实体上限解释为批准上述候选、其他全局 Body 准入或进程内存预算。五个活动执行名额不构成请求 Body 读取/解析阶段的并发上限；1 MiB 也不是 Python 整个进程内存上限。

### 6. 未改变的冻结规则

v1.5 五类 INTERRUPTED 原因与对应错误码保持原样，不新增 FAILED 原因，不改变合法 done 与无合法 done 的入口边界。Java 180 秒业务 deadline、Grant 210 秒 TTL、正常 Finish 的认证/授权/期限规则、失败收敛事务与幂等语义、COMMIT UNKNOWN 和资源终止确认规则均不变。

本章仅冻结输入限制和上线兼容前提，不修改数据库结构、迁移、SSE 字段、容量或其他传输预算，不批准新的 D3 竞争规则、失败收尾或恢复调度。完成文档同步后停止，等待负责人审核，不自动进入 B5-1 开发。

## V15-B Supplement v1.7 — B5 Execution Coordination and Recovery

- 版本：v1.7。
- 冻结日期：2026-11-14。
- 负责人批准状态：已正式批准 B5 最终方案。
- 适用范围：D3 单一终态决策门、独立过期执行恢复、Java HTTP/History/接收传输预算、SSE 响应实体累计 16 MiB 上限及建流前失败处理。
- 历史保留：本章仅在末尾追加，完整保留 v1.0～v1.6 原始内容，不删除、覆盖或重写任何历史章节。
- 优先级：本章与 [API.md](API.md) 第 18 节 v0.16 在本次明确覆盖的 B5 事项上补充或覆盖历史表述；v1.6 及 API v0.15 的 question、J01 请求实体和历史兼容规则原样有效。
- 本次将 v1.6 中仍列为候选的相应传输预算正式冻结，并批准本章规定的协调和恢复规则；历史“未批准”记录保留为当时状态，不再构成这些事项的未决项。
- 实现边界：本轮只追加契约文档，不表示实现、真实 HTTP/SSE、数据库或恢复验收已经通过，不授权自动开始代码开发、测试、启用恢复或上线。

### 1. 三维状态分离

每个 execution 分别维护：

- selected_path：终态处理路径的选择。
- persistence_outcome：数据库持久化结果。
- resource_state：任务、连接、队列及缓冲资源的实际终止和释放情况。

路径选择不代表数据库已经提交；数据库已提交不证明 Java 接收任务或 Python 任务、连接及队列已经终止。发出取消、关闭请求或开始清理均不单独构成资源终止证明。

以上为内部协调事实，不新增数据库 execution.status，不新增数据库字段或第二套 Finish 状态机。

### 2. D3 单一决策门及线性化点

每个 execution 独占一个串行化决策门。完整 EOF、Java 可信取消、真实 deadline 和已有执行流异常进入同一个决策体系，不允许正常 Finish 与失败收敛分别取得写入权。

线性化点是在同一互斥区内完成候选资格检查、读取 Java Clock，并将 OPEN 一次性改为已选择路径的操作。

互斥区内禁止网络请求、数据库事务及等待任务退出。持久化与资源清理在互斥区外执行，但不得因此重新开放或切换已决路径。

### 3. 完整 EOF 资格

完整合法 EOF 必须同时满足：

1. HTTP SSE 正文自然 EOF。
2. Decoder.endOfInput() 成功。
3. Validator 未失败。
4. Collector.endOfInput() 成功。
5. 已收到合法 done。
6. requestId、execution_id、conversation_id 等身份绑定全部验证成功。

仅收到 done 不构成完整 EOF；主动关闭流不替代自然 EOF。done 后非法尾帧、不完整帧、身份或序号错误不能通过上述完成检查，非法内容不得进入已验证部分回答。

只使用现有 Decoder、EventValidator、ResultCollector 的验证和完成能力，不另建替代实现，不把 Python ENCODED 或 HANDED_OFF 当作 Java PERSISTED。

### 4. 决策优先级与正常 Finish 边界

- 已决路径不可切换。
- 完整合法 EOF 选择正常 Finish，四种合法 done（SUCCEEDED、PARTIAL、FAILED、INTERRUPTED）全部进入正常 Finish。
- 完整合法 EOF 即使在 deadline 后完成，仍走正常 Finish；取得决策权不代表取得成功资格。
- 没有完整合法 EOF 且 Java Clock 显示 deadline 已到，即 now >= deadline_at，选择 TIMEOUT；不能因为监控线程尚未执行而使用旧时间判断。
- 没有完整合法 EOF、尚未超时，可信取消与非超时流异常按有效候选先取得决策权。
- 用户主动取消必须来自 Java 可信信号，不能根据 HTTP 客户端断开或取消网络请求推断。
- 正常 Finish 保留原有登录态重新认证、授权、deadline、锁、事务和 COMMIT 核实规则，不降低或绕过原有检查。
- 正常 Finish 被拒绝、确认回滚或 UNKNOWN 后，不得自动切换失败收敛路径，也不得因重新派发而取得第二次写入机会。
- 中断路径已经选定后，后到 done 不触发正常 Finish；正常 Finish 已选定后，后到取消不触发另一条失败写入。

沿用 v1.5 五类无完整合法完成证据的中断原因：TIMEOUT 对应 INTERRUPTED / AGENT_TIMEOUT；可信取消、意外断流、缺少合法 done 及其他非超时执行流异常对应 INTERRUPTED / AGENT_EXECUTION_FAILED。不新增 FAILED 原因，不修改合法 done 的现有终态语义。

### 5. 持久化结果与 UNKNOWN

persistence_outcome 分别记录：

- NOT_STARTED。
- IN_PROGRESS。
- COMMITTED。
- ROLLED_BACK。
- UNKNOWN。

不能把异常统一描述为提交失败，也不能将路径已选择、方法开始调用或已累积回答描述为 COMMITTED。正常 Finish 的认证、授权或期限拒绝保留原有结果，不伪造提交状态。

UNKNOWN 的原调用及决策门：

- 不重写。
- 不重试。
- 不重放 Grant。
- 不撤销 Grant。
- 不宣称成功。
- 不重新开放或切换已决路径。
- 允许独立的新事务执行锁定只读核实，不用重复 INSERT 或 UPDATE 探测提交结果。

只读核实沿用既有数据库归属、原 requestId、执行状态、消息内容和序号证据校验；连接、锁等待或证据仍不确定时继续保持 UNKNOWN。独立恢复适用的后续条件见下一节，不将独立恢复当作原调用的自动重试。

### 6. 独立过期执行恢复

恢复仅适用于同时满足以下条件的执行：

- execution_source 为精确 CHAT_API。
- 当前数据库状态为 RUNNING。
- deadline_at <= Java Clock 当前时间。

NULL、其他来源、未过期或已有终态均不自动恢复。

| 参数 | 冻结值 |
|---|---:|
| 默认启用 | false |
| 启动恢复 | 显式启用后一次有界检查 |
| 周期 | 5 秒 fixed delay |
| 单批候选 | 最多 100 条 |
| 停止发起新事务预算 | 5 秒 |
| 同实例任务重叠 | 禁止 |

默认关闭时不进行全局恢复扫描或写入。B5-3 验收后，仍须负责人明确启用；本次文档冻结不等于启用授权。

5 秒“停止发起新事务预算”限制本轮继续发起恢复事务，不代表已经开始的数据库事务、锁等待或核实一定在该时刻结束。原有短事务预算继续有效，不按候选数量重复获得无限执行预算，不延长业务 deadline。

恢复必须遵守：

1. 沿用既有来源列结构检查，不执行迁移。
2. 按 conversation → execution 顺序加锁。
3. 在锁后重新读取 Java Clock，重新核验数据库归属、来源、状态和 deadline，不使用加锁前候选快照决定写入。
4. 只将符合条件的记录更新为 INTERRUPTED / AGENT_TIMEOUT，duration_ms 保持 NULL。
5. 不插入助手消息，不推进消息序号，不覆盖已有终态。
6. 数据库确认提交后才撤销 Grant；撤销失败不推翻已提交终态。
7. 恢复与正常 Finish、失败收敛竞争时，遵守相同锁顺序并以锁后最新数据判断，不修改正常 Finish 认证规则。
8. 数据库终态不证明 Python 任务或 Java HTTP 接收资源已经终止，资源仍按各自生命周期确认。

UNKNOWN 的独立恢复规则：

1. 首先执行独立锁定只读核实，不能直接把 UNKNOWN execution 交给写恢复。
2. 核实不确定时不执行恢复写入，不提前撤销 Grant。
3. 只有锁定读取证明当前记录仍为符合条件的过期 RUNNING，才允许执行独立超时恢复事务；该事务仍需按上述锁顺序重新核验当前条件。
4. 独立恢复事务确认提交后，才按恢复路径撤销 Grant。
5. 不得将独立恢复描述为原事务已确认回滚，不重放原 Finish 或失败收敛回调，不重新开放原决策门。
6. 应用重启不自动重派旧 execution 或旧 Grant；原内存门或提交证据丢失不构成回滚证明，仍按上述锁定核实和独立恢复条件处理。

本节在明确覆盖范围内补充历史 UNKNOWN 保护及默认关闭恢复的调度责任；不允许未经核实的重写、重试或授权重放。数据库索引、结构和历史 NULL 保护规则不变，不作吞吐量或整个恢复轮次硬时限承诺。

### 7. 建流前失败

- 新 question 超过 16,384 UTF-8 bytes 时，在 Start 创建 execution 的数据库事务之前返回 400 PARAM_INVALID；不创建 execution、USER 或 Grant，不调用 J01。
- 已创建 execution 后发生本地请求装配失败，保留原错误分类，不把既有记录描述为从未创建。
- J01 Body 超过 1,048,576 bytes，使用既有 400 PARAM_INVALID 和五字段 HTTP JSON 错误信封；保留认证及 Header 校验顺序，在无界 Body 缓冲及 JSON 解析之前拒绝。
- 建流前不发送 SSE error、done 或心跳，不因返回 HTTP 错误而虚报资源已经结束。
- 上述已创建执行的建流前失败不新增 FAILED 原因，不扩大 v1.5 五类 INTERRUPTED，不立即调用失败收敛。
- 后续由独立过期恢复处理符合条件的 RUNNING；恢复默认关闭及启用审批要求继续有效。
- P01 明确拒绝、不确定结果、协议异常和 HTTP 错误追踪 ID 继续遵守 v1.4；不改变其 HTTP/code 和 requestId 映射，不自动重试或重放旧 Grant。

对于本节覆盖的已创建执行建流前失败，历史立即失败更新或立即撤销授权的表述由本节取代；Grant 签发失败补偿及合法 done 走正常 Finish 的规则保持原样。原 execution.request_id 始终保留，HTTP 错误追踪 UUID 不得替代执行身份。

### 8. 阶段责任与传输契约

- B5-1：请求装配、专用 History 查询、Java HTTP Client、Java SSE Receiver、Python J01 有界 Body 读取及对应测试。
- B5-2：D3 决策门、可信取消、deadline 竞争、独立过期恢复、UNKNOWN 和资源生命周期。
- B5-3：真实跨服务完整链路验收。

Java HTTP、History 与接收预算正式采用 API 第 18 节 v0.16：Connect Timeout 3 秒、Response Header Timeout 自派发起 10 秒、Error Body Limit 32 KiB、History 最多 20 条消息/10 个完整轮次、单条 content 32 KiB、总 content 128 KiB、SSE 不设独立 Idle Timeout、原始 Overall Deadline 180 秒、Receive Buffer 8 KiB、SSE 响应实体累计 16 MiB。

History 按同商家、用户、会话中的完整 SUCCEEDED 轮次选择，排除当前执行及不完整、PARTIAL、FAILED、INTERRUPTED 结果；单条超限跳过整轮，最近合格轮次优先，最终保持原始顺序，不截断、不拆分，按实际 UTF-8 content 字节计量。此预算不能替代 v1.6 的整个 J01 JSON 实体 1 MiB 上限。

SSE 总量计入业务帧、心跳、LF/CRLF 和所有实际 SSE 实体字节，不计 HTTP chunk framing，必须增量计数，不缓存整条响应。超过 16,777,216 bytes 停止接收，不接受后续 delta，不伪造 done，不自动重试；超限故障按既有非超时流异常分类为 INTERRUPTED / AGENT_EXECUTION_FAILED，并服从本章 D3 已决路径和真实 deadline 的竞争规则。不修改原有单帧、delta、Mock 文本及 EventBuffer 容量限制。

本章不改变 180 秒 Java deadline、210 秒 Grant TTL、正常 Finish 的认证与授权、合法 done 终态规则、失败收敛原子性及资源所有权；不新增 HTTP 接口、请求字段、业务错误码、数据库表字段或迁移。持续背压、取消及整体 5 秒关闭等待预算仍按既有冻结规则执行，不将取消请求或等待预算耗尽当作资源终止证明。

Python B5-1 生产修改仅限 app/j01.py 的 J01 有界 Body 读取和超限处理，测试限对应 J01 HTTP 及必要 Loopback HTTP 测试；不修改 P01Client、ExecutionOrchestrator、ExecutionRegistry、SSETransport、EventBuffer、SSEEncoder 或其他 Python 生产模块。

本次冻结不代表代码和环境已满足上述规则，不代表静态文档检查等同于真实 HTTP/SSE 或数据库验收，不授权 Git 提交或自动进入下一阶段。文档追加及检查完成后停止，等待负责人审核。
