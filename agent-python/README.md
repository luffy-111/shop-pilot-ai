# Python Agent 服务

当前已实现 V15-B1 内部认证配置、P01 Client，以及 V15-B2-1 原子准入、防重注册表和活动名额管理；生产路由仍只有 `/health`。没有 J01、Mock Agent、SSE 或模型调用。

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
| `own_resource` / `confirm_closed` | 登记实际连接、队列或缓冲的所有权，在真正终止后确认；不得在清理失败或仅请求取消时确认 |
| `return_slot` | 所有登记资源终止且生命周期已收敛后，幂等归还活动名额；保留防重记录 |
| `release` / `reclaim` | 保护期限与资源条件均满足后进入 RELEASED 并删除记录，不长期保留 RELEASED 墓碑 |

任务、P01、连接、队列、缓冲分别登记。不存在的资源不登记，本轮没有虚构 SSE 连接或已关闭的事件队列。任务须在获得预留后、开始工作前登记；关闭准入后不得创建新资源。未确认资源由所有者继续保留，后续阶段必须在 finally 中完成真实清理和确认。注册表不执行第三方资源关闭函数，也不保存队列、连接对象或完整业务正文。

状态路径为 RESERVED → RUNNING → TERMINAL/ABANDONED → RELEASED；P01 明确拒绝、未发出时安全取消或不确定结果保护期结束，可从 RESERVED 安全释放。禁止终态回退。状态变化本身不归还名额；清理失败仍保留资源归属。不确定 P01 保持 RESERVED，不重试、不重发，网络等全部资源终止后可先归还名额，记录至少保留首次预留后 210 秒。

终态记录保留到 `max(deadline_at + 30 秒, grant_expires_at)`。映射方式为收到可信 P01 时的 `monotonic + (Java 时间点 - server_time)`，只依赖 Java 时间差；响应传输耗时可能使本地保护更长，不提前缩短保护，不以本地时间授予执行权限。所有持续时间使用可注入 monotonic；RUNNING 不因计时到期被删除。Java Clock、180 秒业务 deadline 和 210 秒 Grant TTL 不变。

关闭时先停止准入、取消全部已登记任务，再用一次最长 5 秒预算等待全部任务；未确认的连接、队列或缓冲不能靠任务取消自动释放。安全终止后幂等归还名额，未确认时输出仅含数量的诊断并保留注册表，拒绝同进程 lifespan 再次覆盖未确认资源。不自动重放执行或旧 Grant，不承诺跨重启恰好一次。

事件队列、完整 SSE 帧编码、32 事件/256 KiB 单执行缓冲和 1,280 KiB 全局缓冲计量、真实背压及发送交接由后续 B2/B3 实现。本轮资源接口只登记所有权，不宣称已经实现队列或字节预算；应用层缓冲预算也不是 Python 整个进程内存上限。Mock 核心、正式 J01、SSE 和 Java Finish 均未在本轮实现。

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
