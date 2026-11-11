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
