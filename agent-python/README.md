# Python Agent 服务

当前已实现 V15-B1 内部认证配置、P01 Client、V15-B2-1 注册表与准入，以及 V15-B2-2 确定性 Mock 和内部异步编排；生产路由仍只有 `/health`。没有 J01、真实 SSE 或模型调用。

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

任务、P01、连接、队列、缓冲分别登记。不存在的资源不登记，本轮没有虚构 SSE 连接或已关闭的事件队列。任务须在获得预留后、开始工作前登记；关闭准入后不得创建新资源。未确认资源由所有者继续保留，后续阶段必须在 finally 中完成真实清理和确认。注册表不执行第三方资源关闭函数，也不保存队列、连接对象或完整业务正文。

状态路径为 RESERVED → RUNNING → TERMINAL/ABANDONED → RELEASED；P01 明确拒绝、未发出时安全取消或不确定结果保护期结束，可从 RESERVED 安全释放。禁止终态回退。状态变化本身不归还名额；清理失败仍保留资源归属。不确定 P01 保持 RESERVED，不重试、不重发，网络等全部资源终止后可先归还名额，记录至少保留首次预留后 210 秒。

终态记录保留到 `max(deadline_at + 30 秒, grant_expires_at)`。映射方式为收到可信 P01 时的 `monotonic + (Java 时间点 - server_time)`，只依赖 Java 时间差；响应传输耗时可能使本地保护更长，不提前缩短保护，不以本地时间授予执行权限。所有持续时间使用可注入 monotonic；RUNNING 不因计时到期被删除。Java Clock、180 秒业务 deadline 和 210 秒 Grant TTL 不变。

关闭时先停止准入、取消全部已登记任务，再用一次最长 5 秒预算等待全部任务；未确认的连接、队列或缓冲不能靠任务取消自动释放。安全终止后幂等归还名额，未确认时输出仅含数量的诊断并保留注册表，拒绝同进程 lifespan 再次覆盖未确认资源。不自动重放执行或旧 Grant，不承诺跨重启恰好一次。

事件队列、完整 SSE 帧编码、32 事件/256 KiB 单执行缓冲和 1,280 KiB 全局缓冲计量、真实背压及发送交接由后续 B2/B3 实现。当前资源接口只登记所有权，不宣称已经实现队列或字节预算；应用层缓冲预算也不是 Python 整个进程内存上限。正式 J01、SSE 和 Java Finish 均未实现。

## B2-2 确定性 Mock 与内部编排

lifespan 使用同一注册表和生产 P01Client 创建 `app.state.execution_orchestrator`。内部调用为 `await orchestrator.run(P01Request(...), grant=..., request_id=..., receiver=...)`；没有新增 HTTP 路由。receiver 必须是异步输出接收器，接收 `ComputedExecution`，只包含预留身份、会话 ID、执行 requestId 和计算结果。

流程为原子 RESERVED → 登记受管任务 → 在锁外请求一次 P01 → RUNNING → 固定 Mock 计算 → 等待 receiver。Mock 仅使用可信 P01Context，不读取调用方自报身份或问题；固定正文明确说明尚未查询真实经营数据，不回显 question，不使用日期、随机数、模型或经营工具。

`MockResult` 将 answer、空 sources 与 `execution_result` 分开。后者严格沿用内部 done 的九个结果字段：无模型、无工具、无继承经营上下文，模型和 Token 字段为 null，数组为空。没有 SUCCEEDED、persisted、assistant_message_id 或整轮 duration_ms 等完成声明。长 question 不进入结果或注册表，P01 Grant 和完整上下文在使用后及时解除编排引用。

P01Rejected 保留 HTTP/code/requestId；P01Uncertain 和其子类 P01ProtocolError 保持不确定分类。三者均不重试。只有实际 RPC 协程完成包括取消清理后，才确认本轮 P01 活动资源结束；共享 HTTPX 连接池仍由 lifespan 管理。不确定结果继续保护首次预留后 210 秒。计算或交接未知异常仅返回脱敏内部错误，不传播底层正文、凭据或异常链。

防重保留继续从 P01 接收时刻加 Java 时间差计算。为防止往返耗时延长执行，B2-2 的执行截止点单独从 P01 发出前的 monotonic 加 Java 剩余时间计算，并同时受 Grant 到期约束。计算前后严格检查剩余预算，授权后的 Worker 和 receiver 共用剩余预算的异步超时；不刷新 180 秒 deadline 或 210 秒 TTL。网络延迟可能使本地提前停止，Java 仍负责最终授权与 Finish 裁决。协作取消不能硬终止拒绝取消的任务，此时继续持有资源名额。

Mock 返回只证明计算完成；receiver 收到对象只证明本地交接。receiver 等待期间保持 RUNNING 和任务所有权。B3 将在真实传输完成后自行调用既有 `terminal(..., done_sent=True)`；编排不调用该接口。receiver 返回而没有真实终态确认、失败或取消时，按 ABANDONED 收敛。测试中的 SimulatedDoneReceiver 只存在于测试文件，不作为生产完成证明；任何 Python 结果都不声明 Java 已提交。

调用方取消时请求取消受管任务，并最多等待一次 5 秒预算；任务未确认结束则保留名额。任务真正结束的回调只断开 Task 引用；主编排主动 reconcile，迟到清理在后续准入、计数、快照或回收操作中于锁内安全收敛。名额归还幂等，保留期未满不删除防重记录。没有额外任务注册表、事件队列、模拟 SSE 连接或自动授权重放。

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
