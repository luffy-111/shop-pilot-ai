# Python Agent 服务

当前已实现 V15-B1 内部认证配置、P01 Client、V15-B2-1 注册表与准入、V15-B2-2 确定性 Mock 编排，以及 V15-B2-3 已编码事件缓冲和容量管理；生产路由仍只有 `/health`。没有 J01、正式 SSE 编码器、真实 SSE 发送或模型调用。

## 配置与启动边界

通过环境变量提供以下配置，不加载或保存真实凭据到仓库：

| 名称 | 用途 |
|---|---|
| PYTHON_TO_JAVA_SERVICE_KEY | Python 调用 Java P01 的服务凭据 |
| JAVA_TO_PYTHON_SERVICE_KEY | 验证未来 Java 调用 Python 的服务身份 |
| JAVA_INTERNAL_BASE_URL | Java 内部服务源地址，只含 HTTP/HTTPS 协议、主机及可选端口 |

两个密钥必须独立且非空，缺失、空白或相同时 FastAPI lifespan 启动失败。没有默认密钥或降级模式，不输出密钥和原始 Grant。Java 地址不接受用户信息、查询、片段或业务路径；客户端固定调用 `POST /internal/v1/agent/context`。

Python 3.11；HTTPX 0.28.1 已从开发依赖移入运行时依赖，其他依赖版本保持锁文件既有版本。本阶段不引入新的第三方库。

## P01 使用规则

应用 lifespan 创建共享 HTTPX AsyncClient 和 `app.state.p01_client`，关闭时释放客户端。禁用传输重试、自动重定向及环境代理继承；启动和健康检查不会向 Java 发请求。

内部调用通过 `P01Client.fetch_context(P01Request(...), grant=..., request_id=...)`，只接受 CHAT、execution_id、conversation_id，原样传递执行 requestId 与原始 Grant。身份和 question 只来自 Java 的已验证响应，不接收 Python 自报的商家或用户身份作为授权输入。

响应严格验证标准信封、13 字段白名单、ID、UTC 毫秒时间、授权范围及执行绑定；未确认策略必须显式为 null。

- `P01Rejected`：收到合法明确错误信封，保留 HTTP 状态、code 和错误追踪 ID，包括 AUTH_STATE_UNAVAILABLE。
- `P01Uncertain`：网络结果不确定。
- `P01ProtocolError`：响应无法验证，属于未取得可信结果。

三种失败都不会自动重试。客户端不自行释放防重标记；执行调用方须通过下述注册表接口报告结果和资源终止情况，本轮不新增执行派发入口。不得打印请求头、响应正文或凭据。

## B2-1 注册表与资源所有权

`app.state.execution_registry` 由 lifespan 初始化，仅支持单 Worker、单进程、单实例和同一个事件循环。`ExecutionRegistry.reserve(execution_id)` 在一把异步锁内检查重复、回收已安全释放的记录、检查 5 个活动名额和 512 条注册表容量，并创建 RESERVED。网络调用不在锁内，准入不创建任务、不请求 P01、不等待容量变空。

内部拒绝 `AdmissionRejected` 沿用既有 code/status_code：受保护重复为 409 EXECUTION_ALREADY_RUNNING；活动名额或注册表已满均为 429 RATE_LIMITED，reason 区分内部原因。本轮不创建 HTTP 错误映射或新业务错误码。

调用方必须保留返回的 `Reservation` 原对象作为本次记录身份，不能仅凭 execution_id 释放资源。安全释放后相同 ID 可以建立新预留，旧记录或旧资源凭据不能操作新预留。

| 接口 | 调用方责任 |
|---|---|
| `begin_p01(reservation)` | 发请求前登记 P01 资源，只允许一次；实际请求仍在锁外进行 |
| `p01_rejected` / `p01_uncertain` | 分别报告可信拒绝或不确定结果；都不代替网络关闭确认 |
| `cancel_before_p01` | 仅限确认尚未发出 P01、未启动执行的取消 |
| `start_running(reservation, context)` | 仅传入现有 P01 Client 已验证且 execution_id 匹配的 P01Context；只复制时间元数据 |
| `terminal(..., done_sent=True)` | 仅用于调用方确认完整 done 已交接；生成结果、入队不满足条件，真实确认留给 B3 |
| `abandon(reservation)` | RUNNING 未完整结束时标记 ABANDONED；任务异常由后续执行核心在异常路径报告 |
| `track_task(reservation, task)` | 登记同事件循环实际任务；任务真正结束后断开任务引用并取回异常，不保存异常对象 |
| `start_task(reservation, operation)` | B2-2 使用的受管编排任务，原子创建并登记，实际执行在锁外；同一记录只能创建一个编排任务 |
| `remaining_seconds(reservation)` | 从 P01 发出前锚定的本地执行剩余预算，仅用于协作式停止，不替代 Java 最终期限裁决 |
| `reconcile(reservation)` | 受管任务真正结束后收敛状态和资源；未确认资源继续保留，不能操作已替换的记录 |
| `own_resource` / `confirm_closed` | 登记实际连接、队列或缓冲的所有权，在真正终止后确认；不得在清理失败或仅请求取消时确认 |
| `return_slot` | 所有登记资源终止且生命周期已收敛后，幂等归还活动名额；保留防重记录 |
| `release` / `reclaim` | 保护期限与资源条件均满足后进入 RELEASED 并删除记录，不长期保留 RELEASED 墓碑 |

任务、P01、连接和缓冲分别登记；B2-3 的实际事件队列与在途帧共同由独占 BUFFER 资源保护，没有虚构 SSE 连接。任务须在获得预留后、开始工作前登记；关闭准入后不得创建新资源。未确认资源由所有者继续保留，后续阶段必须在 finally 中完成真实清理和确认。注册表不执行第三方资源关闭函数，也不保存队列、连接对象或完整业务正文。

状态路径为 RESERVED → RUNNING → TERMINAL/ABANDONED → RELEASED；P01 明确拒绝、未发出时安全取消或不确定结果保护期结束，可从 RESERVED 安全释放。禁止终态回退。状态变化本身不归还名额；清理失败仍保留资源归属。不确定 P01 保持 RESERVED，不重试、不重发，网络等全部资源终止后可先归还名额，记录至少保留首次预留后 210 秒。

终态记录保留到 `max(deadline_at + 30 秒, grant_expires_at)`。映射方式为收到可信 P01 时的 `monotonic + (Java 时间点 - server_time)`，只依赖 Java 时间差；响应传输耗时可能使本地保护更长，不提前缩短保护，不以本地时间授予执行权限。所有持续时间使用可注入 monotonic；RUNNING 不因计时到期被删除。Java Clock、180 秒业务 deadline 和 210 秒 Grant TTL 不变。

关闭时先停止准入、取消全部已登记任务，再用一次最长 5 秒预算等待全部任务；未确认的连接、队列或缓冲不能靠任务取消自动释放。安全终止后幂等归还名额，未确认时输出仅含数量的诊断并保留注册表，拒绝同进程 lifespan 再次覆盖未确认资源。不自动重放执行或旧 Grant，不承诺跨重启恰好一次。

B2-3 已实现 32 事件/256 KiB 单执行和 1,280 KiB 全局已编码帧预算。完整 SSE 编码、真实发送背压与传输交接由 B3 实现；应用层缓冲预算不是 Python 整个进程内存上限。正式 J01、SSE 和 Java Finish 均未实现。

## B2-2 确定性 Mock 与内部编排

lifespan 使用同一注册表和生产 P01Client 创建 `app.state.execution_orchestrator`。内部调用为 `await orchestrator.run(P01Request(...), grant=..., request_id=..., receiver=...)`；没有新增 HTTP 路由。receiver 必须是异步输出接收器，接收 `ComputedExecution`，只包含预留身份、会话 ID、执行 requestId 和计算结果。

流程为原子 RESERVED → 登记受管任务 → 在锁外请求一次 P01 → RUNNING → 固定 Mock 计算 → 等待 receiver。Mock 仅使用可信 P01Context，不读取调用方自报身份或问题；固定正文明确说明尚未查询真实经营数据，不回显 question，不使用日期、随机数、模型或经营工具。

`MockResult` 将 answer、空 sources 与 `execution_result` 分开。后者严格沿用内部 done 的九个结果字段：无模型、无工具、无继承经营上下文，模型和 Token 字段为 null，数组为空。没有 SUCCEEDED、persisted、assistant_message_id 或整轮 duration_ms 等完成声明。长 question 不进入结果或注册表，P01 Grant 和完整上下文在使用后及时解除编排引用。

P01Rejected 保留 HTTP/code/requestId；P01Uncertain 和其子类 P01ProtocolError 保持不确定分类。三者均不重试。只有实际 RPC 协程完成包括取消清理后，才确认本轮 P01 活动资源结束；共享 HTTPX 连接池仍由 lifespan 管理。不确定结果继续保护首次预留后 210 秒。计算或交接未知异常仅返回脱敏内部错误，不传播底层正文、凭据或异常链。

防重保留继续从 P01 接收时刻加 Java 时间差计算。为防止往返耗时延长执行，B2-2 的执行截止点单独从 P01 发出前的 monotonic 加 Java 剩余时间计算，并同时受 Grant 到期约束。计算前后严格检查剩余预算，授权后的 Worker 和 receiver 共用剩余预算的异步超时；不刷新 180 秒 deadline 或 210 秒 TTL。网络延迟可能使本地提前停止，Java 仍负责最终授权与 Finish 裁决。协作取消不能硬终止拒绝取消的任务，此时继续持有资源名额。

Mock 返回只证明计算完成；receiver 收到对象只证明本地交接。receiver 等待期间保持 RUNNING 和任务所有权。B3 将在真实传输完成后自行调用既有 `terminal(..., done_sent=True)`；编排不调用该接口。receiver 返回而没有真实终态确认、失败或取消时，按 ABANDONED 收敛。测试中的 SimulatedDoneReceiver 只存在于测试文件，不作为生产完成证明；任何 Python 结果都不声明 Java 已提交。

调用方取消时请求取消受管任务，并最多等待一次 5 秒预算；任务未确认结束则保留名额。任务真正结束的回调只断开 Task 引用；主编排主动 reconcile，迟到清理在后续准入、计数、快照或回收操作中于锁内安全收敛。名额归还幂等，保留期未满不删除防重记录。B2-3 的事件缓冲仍依附同一注册表，不新增执行防重系统、模拟 SSE 连接或自动授权重放。

## B2-3 已编码帧缓冲与资源清理

lifespan 创建共享 `app.state.event_buffers`，`await event_buffers.open(reservation)` 为该次预留创建一个 EventBuffer。注册表的独占 BUFFER 资源保护排队帧、在途帧及等待者的生命周期；不允许为同一执行另建队列绕过限制。注册表只保留资源元数据和停止信号，不保存帧正文。

`await buffer.put(encoded_frame)` 只接收非空、不可变、合法 UTF-8 bytes，完整帧不得超过 16 KiB。接口不编码或解析 SSE，B3 必须传入包含封装与分隔符的最终编码结果。单个 delta 的 4 KiB 和累计 Mock delta 的 64 KiB 校验仍须由 B3 在拥有可信文本及正式编码器的阶段实施，不能根据整帧长度推断已通过这些检查。

同一把容量锁原子检查和更新：单执行未完成交接事件不超过 32、字节不超过 256 KiB、全局字节不超过 1,280 KiB。排队与已取出未交接帧都计入，出队不归还容量。容量锁内没有网络调用、用户回调、注册表调用或阻塞等待；注册表锁与容量锁从不嵌套。

`await buffer.take()` 返回唯一 Handoff，绑定当前发送任务。该任务在真实传输层完成交接后才可 `await buffer.acknowledge(handoff)`；首次确认精确归还，重复确认不重复扣减。凭据不能跨缓冲或记录代次使用。确认不证明远端收到 SSE，更不表示 done 或 Java 提交。释放会清除凭据间接持有的帧正文，发送任务不得把未完成的持有权暗中转交给未登记后台任务。

容量不足使用首次受阻 monotonic 起点等待，连续达到 5 秒抛出内部 BackpressureTimeout，保留 INTERNAL_ERROR 类别，不使用 AGENT_UNAVAILABLE。虚假唤醒不刷新预算；正常等待下一事件没有背压计时。本接口每个执行最多保留一个容量等待生产者和一个空队列等待消费者；额外并发等待调用立即以内部 BufferBusy 拒绝，不建立等待任务队列，也不增加公开业务错误码。每个候选帧本身最多 16 KiB，尚未准入的候选只由该有界调用持有，不伪装成已入队帧。

`await buffer.close()` 停止入队，安全销毁未取出的帧；实际发送方仍活动时保留在途帧及预算，并返回 False。`await buffer.abort()` 还会请求取消注册表中其他相关任务；当前调用通过异常退出，不把 cancel 请求作为终止证明。TERMINAL/ABANDONED 只发出停止信号，不自动清空容量。

发送方必须登记到 ExecutionRegistry，并在清理路径关闭 buffer。在发送任务真正退出后调用 `await event_buffers.reap()`，才可安全销毁未确认交接的在途帧；这属于丢弃，不伪造成功交接。注册表确认失败保留缓冲与资源凭据，允许安全重试。只有关闭、全部帧释放且等待调用均退出后，才确认 BUFFER 资源终止并尝试归还活动名额。

进程关闭先停止所有缓冲并销毁安全排队帧，再让原注册表对全部任务共用一次最长 5 秒等待，随后 reap 和刷新报告；不会逐缓冲叠加等待。未确认在途资源继续保留缓冲、全局计数及注册表名额，只输出脱敏数量诊断。

本轮保留 B2-2 的 receiver 接入点，没有生产级 Mock→SSE 编码适配器。测试注入的确定字节和模拟交接器仅验证内部接口，不能视为真实 SSE 端到端验收。

## 普通测试

在本目录使用项目 `.venv` 执行：

```powershell
.\.venv\Scripts\python.exe -m pytest -q
```

测试显式设置不同的假密钥，使用 TestClient 生命周期及 HTTPX MockTransport，不连接真实 Java、MySQL、Redis或模型。Mock 测试不代表跨服务真实集成验收通过。

B2-1 定向测试：

```powershell
.\.venv\Scripts\python.exe -m pytest -q tests/test_execution_registry.py tests/test_execution_lifespan.py
```

并发和保留期限测试使用 asyncio 与 fake monotonic，不使用 sleep。关闭超时测试注入等待结果，检查所有任务共用一次 5 秒预算，不等待真实时间流逝。静态检查可使用标准库 AST 解析 app/tests 全部 Python 文件，无需增加检查依赖。

B2-2 定向测试：

```powershell
.\.venv\Scripts\python.exe -m pytest -q tests/test_mock_worker.py tests/test_execution_orchestrator.py
```

使用受控 P01、Worker、接收器、fake monotonic 及 HTTPX MockTransport 覆盖生产 P01Client，不发起真实网络请求。模拟超时和 done 交接均限定在测试中；不代表真实 SSE、背压或 Java Finish 验收。

B2-3 定向测试：

```powershell
.\.venv\Scripts\python.exe -m pytest -q tests/test_event_buffer.py
```

背压边界使用 fake monotonic、事件和注入等待器；进程关闭预算用受控未终止任务验证，不依赖真实 sleep。
