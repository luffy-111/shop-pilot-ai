# Python Agent 服务

当前已实现 V15-B1 内部认证配置、P01 Client、V15-B2 注册表/Mock/事件缓冲、V15-B3-1 SSE 编码、B3-2 第一批前置就绪与第二批正式 ASGI SSE 传输。生产路由为 `/health` 和 `POST /internal/v1/agent/stream`，J01 默认仍使用确定性 Mock Worker。独立的千问 Provider 见下节。

## Phase 08-B2-A 千问 Provider

使用 OpenAI Python SDK `3.57.0` 的 `AsyncOpenAI`，由 `uv.lock` 锁定。适配器不参与 J01 启动。调用方显式加载 `LLMSettings`，在 `async with QwenProvider(settings)` 内调用 `await provider.complete(messages, remaining_seconds=..., tools=..., on_text=...)`。文本分片由可选异步回调接收，成功结果携带实际模型名、结束原因及本次用量。工具参数按索引组装，确认合法终止并解析成 JSON 对象后交给调用方验证。收到 `length` 或内容过滤终止时，调用失败并保留已收到的用量。

请求发送、响应头、所有流分片和文本回调共用 `min(60 秒, 剩余执行时间)` 的单调时钟期限。SDK 重试关闭，HTTP 禁止重定向和环境代理。调用方继续负责整轮 180 秒及最多 6 次模型、5 次工具的计数。思考分片仅在有工具定义时有界暂存，只有合法工具调用结果可通过 `tool_followup_message()` 组装同一执行内的下一次请求。该消息只供模型交互，不能用于日志、公开 SSE 或持久化。

每个 Provider 仅允许一个在途调用，同一上下文可串行调用。`complete()` 在模型结果、超时或取消之后，最多协作等待响应清理 1 秒。正常退出 Provider 上下文另最多等待客户端关闭 1 秒。若响应清理已超出预算，上下文退出不再等待同一关闭。主错误和外部取消保持原语义，正常结果的响应清理未确认时返回 `cleanup_unconfirmed`。

未确认关闭的客户端立即停止接收新调用。Provider 保有在途任务，等它实际退出后才关闭客户端。调用方可检查 `cleanup_status`，或用 `wait_closed()` 额外观察最多 1 秒。`pending` 表示关闭工作仍在执行，`unconfirmed` 表示关闭被中断或失败，只有 `closed` 表示已确认完成。关闭工作依赖事件循环存续。底层 I/O 若拒绝退出，事件循环或进程关闭本身仍可能等待。

Provider 调用期间抑制 SDK 和 HTTP 传输可能包含原始响应头的日志。清理故障仅记录固定诊断信息。

PyCharm 可创建模块运行配置，模块名为 `app.clients.qwen_smoke`，参数为 `--live`，工作目录为 `agent-python`，解释器为该目录的 Python 3.11 `.venv`。在该运行配置中注入以下环境变量，密钥不写入仓库或共享运行配置。

| 环境变量 | 真实调用配置 |
| --- | --- |
| `LLM_PROVIDER` | 显式设置为 `qwen` |
| `LLM_API_KEY` | 必填，由本机运行环境注入 |
| `LLM_BASE_URL` | 可选，默认 `https://maas.qianwenaiapi.com/compatible-mode/v1`。覆盖值须由部署者确认可信 HTTPS 地址 |
| `LLM_MODEL` | 可选，默认 `qwen3.7-plus` |
| `LLM_ENABLE_THINKING` | 可选，未设置时省略参数。显式传 `true` 或 `false`，平台拒绝时直接报告参数错误 |
| `LLM_MAX_OUTPUT_TOKENS` | 可选，默认 `512`，发送为 `max_completion_tokens`，包含思考和回答 |

在 `agent-python` 目录执行以下命令。仅负责人配置密钥并显式启用时发起付费请求，最多两次，每次输出预算不超过 512 Token。只发送固定合成输入，分别验证普通文本和一个模拟工具调用。仅输出实际模型、时延、结束原因和可得用量，不执行工具，也不连接 Java 或数据库。

```powershell
uv sync --locked
.\.venv\Scripts\python.exe -B -m app.clients.qwen_smoke --live
```

离线定向测试使用 `tests/test_qwen_provider.py` 和模拟 HTTP Transport，不消费模型额度。

## 模块目录与入口

```text
app/
├── __init__.py
├── main.py                         # 应用入口、路由注册和依赖组装
├── schemas.py                      # 跨模块共享的数据契约
├── api/j01.py                      # J01 请求预处理与 HTTP 错误信封
├── core/{settings,internal_auth}.py # 配置与服务认证
├── clients/p01_client.py            # Java P01 通信
├── execution/
│   ├── execution_registry.py        # 执行状态、防重和资源归属
│   └── execution_orchestrator.py    # P01、就绪边界与 Worker 编排
├── transport/
│   ├── event_buffer.py              # 已编码帧容量、交接凭据和背压
│   ├── sse_encoder.py               # SSE 事件验证与编码
│   └── sse_transport.py             # 实际 ASGI 发送、断连和清理
└── workers/mock_worker.py           # 当前生产编排使用的确定性 Mock
```

各子包均有空的 `__init__.py`，不重导出模块或创建全局资源。入口保持 `app.main:app`，在本目录可使用 `.\.venv\Scripts\python.exe -m uvicorn app.main:app`；测试目录、文件名和 `tests/real_p01_runner.py` 路径保持不变。

`core` 不依赖执行模块，`clients` 不依赖接口层。事件缓冲依赖注册表确认资源归属，编排器复用其背压异常；这些依赖保持为无循环的模块导入。传输层继续复用 `api.j01` 的既有 HTTP 错误信封函数，接口层不反向导入传输层，由 `main.py` 完成组装。本次不新增 Agent、LLM、RAG、Tools 或 Milvus 空目录。

## 配置与启动边界

通过环境变量提供以下配置，不加载或保存真实凭据到仓库：

| 名称 | 用途 |
|---|---|
| PYTHON_TO_JAVA_SERVICE_KEY | Python 调用 Java P01 的服务凭据 |
| JAVA_TO_PYTHON_SERVICE_KEY | 验证 Java 调用 Python J01 的服务身份 |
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

## Phase 08-B2-B P02 销售统计客户端

`app.clients.p02_client.P02Client` 使用 P01 同样的受信任 HTTPX 客户端配置。实例接收共享 `AsyncClient` 和 `InternalServiceAuth`，当前 J01 默认 Mock 流程尚未接入 P02。

后续 Worker 先以 `P02Request.model_validate(arguments)` 校验四字段参数，再调用：

```python
result = await p02.fetch_sales_summary(
    request, context=verified_p01_context, grant=execution_grant, remaining_seconds=remaining_seconds
)
```

`verified_p01_context` 来自已验证的 P01 响应，`execution_grant` 来自同一 J01 的可信执行入口，`remaining_seconds` 由 Registry 在发起工具调用前取得。模型只提供待校验参数。客户端固定调用 `POST /internal/v1/tools/sales-summary`，原样透传本执行的追踪标头 `X-Request-ID`，不附加 Bearer、Cookie、Query 或租户字段。

请求本地上限 1 KiB，响应按实际未压缩字节计量，上限 128 KiB。服务端金额和计数保留十进制字符串。响应校验区间、口径、信封和按日数据形状，不重算 Java 的统计值。空数据由 `has_data=false` 表示，有订单的零元支付仍为 `has_data=true`。

失败以 `P02Error.kind` 和白名单 `code` 交付。服务端临时追踪 ID 只用于校验错误信封和响应头的一致性。调用采用单调绝对期限，不自动重试，取消向上层传播。HTTP Core 的隐式关闭和客户端显式关闭均在当前任务中进行，各有 1 秒协作等待预算。错误的 `response_closed=True` 表示本次响应关闭已确认，`False` 表示关闭失败或无法确认，`None` 表示没有响应关闭证据。关闭期间调用仍在进行，共享客户端及其连接池仍由调用方管理。`tool_call_id` 仅为请求关联标识。

离线定向测试可用 `python -B -m pytest -q tests/test_p02_client.py` 执行。真实 Java 端到端验收应使用既有受控 CHAT Grant 夹具。

## Phase 08-B2-C 独立 Agent Worker

`AgentWorker(create_provider, p02, registry)` 使用经过 P01 核验的上下文和同一执行的 Grant。受控调用方提供 RUNNING reservation，使用 Registry 的受管任务启动一次 `await worker.run(reservation, verified_context, grant=grant)`。每轮使用独立 QwenProvider，P02 共享连接池沿用调用方所有权。J01 默认使用 Mock Worker。

仅为已授权的销售额和支付订单数意图提供 `get_sales_summary`。显式上海日期“2026 年 11 月 2 日至 3 日”包含首尾两天，对应 UTC 左闭右开区间 `[2026-11-01T16:00:00.000Z, 2026-11-03T16:00:00.000Z)`。现代上海自然日从 1992 年起支持，另支持符合 P02 边界的显式 UTC 毫秒端点和单独输入的明确日期对。

相对日期只使用已授权 P01 的 `server_time`。昨天、前天、上周、上个月为完整上海自然日、周或月。周从周一开始。今天、本周、本月（这个月）从对应上海零点至 P01 锚点，零长度区间拒绝。最近 7 天、最近 15 天及最近半个月都从今天零点向前计算完整上海自然日，不含今天。最终摘要展示 Java 核验的 UTC 区间、币种及口径。

显式和相对日期共用连续区间句式校验。工作日、周末排除、指定日期集合或其他无法表达的限定条件均拒绝。订单数量必须明确为支付订单数。新建、创建或未注明支付状态的订单数，以及同时包含此类指标的请求，均拒绝。

无区间、歧义区间或不支持的业务意图使用既有 `PARAM_INVALID` 失败终帧，不发起模型或工具调用。模型在有效销售任务中没有取得工具结果时使用既有 `TOOL_CALL_FAILED`，不发布模型估算或固定问候语。普通问候继续使用 Java 固定应答规则。

只把本轮问题、受支持的工具和必要的同轮回复交给模型。统计回答按 P02 原值核对全文，篡改时采用确定性的统计文本。普通模型文本的 `sales_verified` 为 `False`，不能当成已核实的销售统计。工具失败停止本轮，并通过脱敏错误和本地记录交付。工具记录仅供后续可信证据设计使用。

每轮最多 180 秒、6 次模型调用和 5 次工具调用，每次模型调用最多 60 秒。两类调用均在启动前重新读取 Registry 剩余期限。仅在 Provider 关闭和待确认工具响应均有证据时归还资源凭据。P02 取消或关闭证据缺失时保留 Registry 记录；后续受控接线需实现相应的资源核实与收敛。

执行 `python -B -m pytest -q tests/test_agent_worker.py` 可离线验证合成销售数据、模型流式分片、参数与授权边界。正式 HTTP 离线验收使用受控 CHAT Grant、专用测试商家和本地模型替身。Real J01 的内部终帧提交工具引用，由 Java 核验 V003 回执并在 Finish 提交后发布可信正文。

## Phase 08-B3-1 受控 J01 Worker

正式 J01 默认使用 `mock`。启用真实 Worker 时，将 Python `J01_WORKER_MODE` 和 Java `execution.agent.worker-mode` 都设为 `real`，并显式开启 Java Runtime。Python 在 lifespan 校验现有 Qwen 配置，缺失或非法配置会拒绝启动。J01 先验证服务身份，再核对 Java 发送的 `X-ShopPilot-Worker-Mode`，一致时才读取业务请求。真实响应沿用独立的 `X-ShopPilot-Internal-SSE: b3-3` 标记。

只有 P01 核验通过、原 reservation 进入 RUNNING 后，真实 Worker 才会取得同一执行的原 Grant。P02 等待关闭期间收到取消时，Worker 继续传播取消，Registry 持有工具关闭观察任务。只有确认该响应已关闭后才归还工具凭据，关闭失败仍保留凭据。

下游 SSE、Qwen 模型连接和单次 P02 请求分别由不同凭据保护。P02 仅在确认响应关闭，或 HTTP Core 确认 TCP 拨号失败且未交付已建立连接时归还工具凭据。关闭证据不足时保留对应记录和名额。共享 Java HTTP 池由 Registry 独立持有，等待 P01 和 P02 凭据结清后执行一次物理关闭。应用关闭时，Worker、模型、工具和共享池使用同一个 5 秒等待预算。预算耗尽时继续保留在途任务与资源所有权，实际确认后清理应用状态。

离线专项入口为 `python -B -m pytest -q tests/test_b3_worker_integration.py`。本批内部结果不作为 Java 可信事实，也不扩展 V15 终帧。

## Phase 08 首次真实经营联调测试入口

Java 测试复用 `ExecutionSalesSummaryHttpIT` 的隔离校验和订单夹具。测试服务器绑定本机回环随机端口，启动前校验 `shop_pilot_auth_test`、UTC、V002 和 Redis DB 15，Runtime 与 Recovery 保持关闭。正式 Start 签发 Grant 后，通过子进程标准输入交给独立 Python Runner。Runner 使用正式 P01/P02 客户端和 Registry，报告只保留核验后的统计、脱敏状态、用量与请求次数。无需启动 Uvicorn 或改动 J01。

从 `backend-java` 目录在同一个 PowerShell 会话运行。需要在进程环境准备 `AUTH_TEST_DB_PASSWORD`、`AUTH_TEST_REDIS_PASSWORD`、确有需要时的 `AUTH_TEST_REDIS_USERNAME`，以及两个相互独立的临时测试服务凭据 `PYTHON_TO_JAVA_SERVICE_KEY` 和 `JAVA_TO_PYTHON_SERVICE_KEY`。IDEA 的运行配置不会自动同步到 PowerShell。Python 子进程使用 `agent-python/.venv/Scripts/python.exe`。

本机先把 Maven 固定到 JDK 17，再用 `-Djvm` 固定 Failsafe 子 JVM。`mvn -v` 应显示 Java 17。重试策略通过 `argLine` 在子 JVM 启动时设置。仅设置 `JAVA_TOOL_OPTIONS` 中的重试属性不会切换 Java 版本。

```powershell
$env:JAVA_HOME = 'D:\Java\jdk-17'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
mvn -v
mvn -B -ntp -o -Pauth-integration "-Djvm=$env:JAVA_HOME\bin\java.exe" '-DargLine=-Djdk.httpclient.disableRetryConnect=true -Djdk.httpclient.enableAllMethodRetry=false' '-Dit.test=ExecutionSalesSummaryHttpIT#phase08WorkerWithFixtureModel' test-compile failsafe:integration-test failsafe:verify
```

以上命令使用离线模型替身并执行真实 Java P01/P02。取得单独授权后，负责人可从交互终端准备 `LLM_API_KEY`，设置 `LLM_PROVIDER=qwen`、`LLM_MODEL=qwen3.7-plus` 和 `SHOPPILOT_PHASE08_ALLOW_LIVE=1`，显式选择以下方法。付费模式要求默认可信千问地址，输出上限 512 Token，CI 环境拒绝进入。凭据通过进程环境注入，Grant 仅通过标准输入交接。

```powershell
mvn -B -ntp -o -Pauth-integration "-Djvm=$env:JAVA_HOME\bin\java.exe" '-DargLine=-Djdk.httpclient.disableRetryConnect=true -Djdk.httpclient.enableAllMethodRetry=false' '-Dit.test=ExecutionSalesSummaryHttpIT#phase08LiveManual' test-compile failsafe:integration-test failsafe:verify
```

请求前限制 P01 一次、模型两次和 P02 一次。测试期望区间内为 12.50 CNY、1 笔支付订单及 PAID_AT_GROSS，右端点订单和其他商家订单必须排除。资源关闭证据不足时用例失败并保留该轮夹具，测试日志会定位本轮执行和命名空间。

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

B2-3 已实现 32 事件/256 KiB 单执行和 1,280 KiB 全局已编码帧预算；B3-1 已实现正式编码。正式 J01、真实发送背压和本地传输交接由下述 B3-2 第二批实现；Java Finish 尚未接入。应用层缓冲预算不是 Python 整个进程内存上限。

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

`await buffer.put(encoded_frame)` 只接收非空、不可变、合法 UTF-8 bytes，完整帧不得超过 16 KiB。缓冲本身不编码或解析 SSE；B3-1 的编码器输出包含封装与分隔符，可直接入队。编码器分别检查单个 delta 4 KiB 与累计 Mock delta 64 KiB，不根据整帧长度推断文本大小。

同一把容量锁原子检查和更新：单执行未完成交接事件不超过 32、字节不超过 256 KiB、全局字节不超过 1,280 KiB。排队与已取出未交接帧都计入，出队不归还容量。容量锁内没有网络调用、用户回调、注册表调用或阻塞等待；注册表锁与容量锁从不嵌套。

`await buffer.take()` 返回唯一 Handoff，绑定当前发送任务。该任务在真实传输层完成交接后才可 `await buffer.acknowledge(handoff)`；首次确认精确归还，重复确认不重复扣减。凭据不能跨缓冲或记录代次使用。确认不证明远端收到 SSE，更不表示 done 或 Java 提交。释放会清除凭据间接持有的帧正文，发送任务不得把未完成的持有权暗中转交给未登记后台任务。

容量不足使用首次受阻 monotonic 起点等待，连续达到 5 秒抛出内部 BackpressureTimeout，保留 INTERNAL_ERROR 类别，不使用 AGENT_UNAVAILABLE。虚假唤醒不刷新预算；正常等待下一事件没有背压计时。本接口每个执行最多保留一个容量等待生产者和一个空队列等待消费者；额外并发等待调用立即以内部 BufferBusy 拒绝，不建立等待任务队列，也不增加公开业务错误码。每个候选帧本身最多 16 KiB，尚未准入的候选只由该有界调用持有，不伪装成已入队帧。

`await buffer.close()` 停止入队，安全销毁未取出的帧；实际发送方仍活动时保留在途帧及预算，并返回 False。`await buffer.abort()` 还会请求取消注册表中其他相关任务；当前调用通过异常退出，不把 cancel 请求作为终止证明。TERMINAL/ABANDONED 只发出停止信号，不自动清空容量。

发送方必须登记到 ExecutionRegistry，并在清理路径关闭 buffer。在发送任务真正退出后调用 `await event_buffers.reap()`，才可安全销毁未确认交接的在途帧；这属于丢弃，不伪造成功交接。注册表确认失败保留缓冲与资源凭据，允许安全重试。只有关闭、全部帧释放且等待调用均退出后，才确认 BUFFER 资源终止并尝试归还活动名额。

进程关闭先停止所有缓冲并销毁安全排队帧，再让原注册表对全部任务共用一次最长 5 秒等待，随后 reap 和刷新报告；不会逐缓冲叠加等待。未确认在途资源继续保留缓冲、全局计数及注册表名额，只输出脱敏数量诊断。

B2-2 的 receiver 接入点继续保留；B3-1 提供正式编码器，B3-2 第二批提供真实发送适配器。B2-3 注入测试字节、B3-1 正式编码后入队及模拟交接都不能代替真实 SSE 传输测试。

## B3-1 内部 SSE 编码与协议校验

`app.transport.sse_encoder` 提供 status、delta、sources、error、done 的严格模型和每执行一个 `SSEEncoder`。从已验证 P01 上下文提供 execution_id、conversation_id 和原 requestId；事件还必须显式提供 seq 与 UTC Z 毫秒 timestamp。编码器不生成时间、不读取 Grant、不持有 question、不替代原注册表的准入防重。

编码固定使用 `event: <白名单名称>\ndata: <单行 JSON>\n\n`，输出不可变 UTF-8 bytes。JSON 转义换行、回车、引号和控制字符，原文不能注入额外 SSE 字段。只输出 event/data，不输出 id 或 retry，不实现 Last-Event-ID 恢复。LF、UTF-8 和注释帧已按 [WHATWG SSE 标准](https://html.spec.whatwg.org/multipage/server-sent-events.html#parsing-an-event-stream) 核对，与 API.md 第 10 节一致。

| 事件模型 | 五个公共字段以外的字段 |
|---|---|
| StatusEvent | stage、message；当前 Mock 仅 planning/generating，不伪造工具、检索或 Java accepted/persisting |
| DeltaEvent | 非空 text；最多 4 KiB UTF-8 |
| SourcesEvent | items；当前 Mock 必须为空数组，允许省略整个 sources 事件 |
| ErrorEvent | code、message、retryable；code 来自 API 第 11 节的 47 个错误码，retryable 必须显式为 bool |
| DoneEvent | status、execution_result；内部结果九字段全部出现，模型/Token/context 为 null，调用数组为空 |

error/done 不产生新业务错误码，BackpressureTimeout 沿用 INTERNAL_ERROR 类别；AGENT_UNAVAILABLE 的根因语义不扩展。编码器只验证结构和错误码集合，具体故障分类及是否允许人工重试由调用方负责，不猜测 retryable、不触发重试。失败或部分失败的结果必须提供稳定 error_code 与不超过 500 字符的脱敏 error_message。

每个连接/执行从 seq=1 开始。本实现连续编码，要求传入 seq 等于 next_seq；后续冻结的 v1.3 同时明确接收端拒绝重复、倒序和跳号，接收端实现仍留给后续阶段。首个业务事件为 status 或立即失败的 error；sources 在 delta 前，status 可穿插；error 后仅允许匹配的 done，done 只能编码一次。SUCCEEDED/PARTIAL 必须已有非空白回答，失败/中断/PARTIAL 必须先有匹配 error，error 后不能 SUCCEEDED。

`split_delta_text` 按 Unicode 字符边界惰性生成不超过 4 KiB 的片段，所有片段仍须经同一编码器校验；累计文本上限为 64 KiB。独立检查最终完整帧的 16 KiB（包括 event/data 封装和分隔符）；JSON 转义膨胀超限也拒绝，不截断。验证和最终编码成功后才推进 seq、累计文本和 done_encoded，失败不消耗配额。

`encoded = encoder.encode(event)` 的 bytes 可直接交给 `await buffer.put(encoded)`，仍受原 32/256 KiB/1,280 KiB 预算约束。编码成功不等于入队或交接成功；入队失败必须进入现有错误/取消路径，不能把已编码的 done 当作已发送。`require_encoded_done()` 仅拒绝缺少合法编码 done 的输入结束，不证明下游接收。编码器不调用 TERMINAL，不写 Java 数据库，也不包含 persisted/assistant_message_id/整轮 duration_ms。

`encode_heartbeat()` 只返回 `b": heartbeat\n\n"`，不消耗业务 seq，不改变任何 deadline、TTL 或保留起点。编码器本身不调度心跳；B3-2 第二批执行 v1.3 的 15 秒调度、事件槽和字节计量、满时跳过且不积攒规则。

编码器测试及 EventBuffer 隔离集成不代表真实传输验收；正式传输实现和独立 TCP 测试见下述第二批。

## B3-2 第一批：J01 前置就绪服务

第一批由 lifespan 复用原认证、P01Client 和编排器创建 `app.state.j01_preflight`。`await j01_preflight.prepare(request, receiver=..., resources=...)` 只返回五字段 JSON 错误响应或内部 `PreparedExecution`；第二批在前置成功后接入正式 SSE，不能把内部对象转换成临时 JSON 成功或空 SSE。

前置服务先检查原始 ASGI Header、重复值及 Java → Python 服务身份，再检查方法、JSON 媒体类型、Accept、原执行 requestId 和 Grant 格式，最后读取 Body。J01 严格要求八字段，拒绝未知字段、类型转换和非法 JSON；支持合法历史和非 null 时间区间，不引入 4000 字符或 20 条历史限制。history 的筛选、统计口径批准和继承上下文来源仍由 Java 负责；P01 不返回这些信息，Python 不声称已验证其来源。

`ExecutionOrchestrator.prepare(J01Request(...), grant=..., request_id=..., receiver=..., resources=...)` 使用原注册表预留、登记一个受管任务、调用一次生产 P01、验证七项绑定、检查本地剩余期限，再返回 PREPARED。PREPARED 是就绪通知，不是新增注册表状态；此时原状态为 RUNNING，受管任务等待显式 `await prepared.start()`，不会自动执行 Mock。`prepared.wait()` 观察执行结果，`prepared.cancel()` 请求取消并最多等待原有 5 秒预算；资源未终止继续持有名额。

可选 `resources(reservation)` 是在受管任务内进入的异步上下文管理器，负责实际资源登记、准备和真实终止后的关闭确认；进入失败不会发出 PREPARED，生命周期覆盖启动等待、Mock 和 receiver。默认仅准备已经登记的编排任务，不虚构 SSE 连接或队列。第二批须在此接入原 EventBuffer 和实际传输资源，发送任务仍必须自行遵守 Handoff 所有权，不能把准备完成当作发送证明。

v1.4 错误映射：可信 P01Rejected 保留十三种原 HTTP/code 和 Java 错误 requestId；P01Uncertain 为 500 INTERNAL_ERROR，P01ProtocolError 为 502 UPSTREAM_PROTOCOL_ERROR，其他本地故障按既有错误码处理。没有可信拒绝时使用 Python HTTP 错误 UUID，绝不替换传给 P01 的 execution.request_id；HTTP Header 和信封 ID 一致，HTTP 信封不增加 retryable。所有前置失败均不产生 SSE 事件。

P01 资源确认失败单独记录固定脱敏诊断，保留原拒绝或不确定分类；未确认资源由原注册表继续保护，不提前归还名额。首次预留后 210 秒保护、180 秒 Java deadline、Grant TTL 和容量常量不变。不自动重试或重放 Grant，不将 Mock 结果、PREPARED、HTTP 响应或 Python 任务结束解释为 done 交接或 Java 持久化成功。

## B3-2 第二批：正式 J01 与 ASGI SSE

正式路径为 `POST /internal/v1/agent/stream`。ASGI 路由把全部方法交给原前置服务，以保留认证优先、405 Allow 和统一 JSON 错误；没有新增公开路由。lifespan 创建共享 `app.state.sse_transport`，不复制 ExecutionRegistry。资源所有者集合只保留活动连接和清理未确认的对象，不负责 execution_id 防重，也不保存 question、Grant 或事件历史。

请求 Body 读取完成、原子准入成功后，先登记实际 ASGI 请求任务、P01 前的断连观察任务和连接归属；后续只有观察任务消费 receive。P01/绑定成功后打开原 EventBuffer 并登记心跳和背压监视任务。PREPARED 后再次检查期限，在受控 ASGI send 中提交 200 SSE，然后显式启动 Mock。HTTP 200 前继续执行 v1.4 JSON 错误和独立追踪 ID 规则；200 后不再写入 JSON。

确定性 Mock 通过原 SSEEncoder 输出 planning、generating、delta、done；失败且仍能交接时发送脱敏 error + 匹配 FAILED done，retryable=false。模型和 Token 字段保持 null，调用数组为空，不伪造 sources 或 Java 落库结果。所有编码帧都进入同一个 EventBuffer；实际 ASGI 发送任务独自完成 take → send → acknowledge，没有把取帧交给子任务。

心跳每 15 秒使用 `try_put()` 原子尝试同一缓冲，满时跳过，不建立等待者，不刷新 deadline/TTL/保留期限。心跳和已出队在途帧均计入事件、单执行与全局字节预算。正常空队列使用持续 take 等待，不用超时取消 take 调度心跳。

EventBuffer 共享入队与发送的首次停滞起点，使用 monotonic；仅真实 acknowledge 取得进展时结束未过期阻塞区间。实际 send 让出执行权后启动发送监视，立即返回不建立虚假阻塞；阶段切换、重复通知和虚假唤醒不刷新 5 秒预算。达到 5 秒后停止正常输出、关闭缓冲并请求协作取消，不向关闭缓冲追加 error/done，不绕过缓冲发送终帧。

ack 在原容量锁内检查断连/关闭/超时及原有 Handoff 身份、执行和发送任务归属。只有完整 done 的 send 返回且合法 ack 成功后才调用原 `terminal()`。确认前观察到断连、发送失败或 ack 失败均不得 TERMINAL；确认之后才观察到的断连不会撤销已有本地确认。HANDED_OFF 仅代表 ASGI 本地交接，不证明 Java 收到、持久化或端到端恰好一次送达。

取消后先请求停止生产和辅助任务，单次连接清理对全部相关任务共用一个 5 秒等待；Batch 2 接管前置取消等待，避免与 Batch 1 的等待叠加。进程关闭先停准入和缓冲，所有注册任务统一由原 registry.shutdown 等待一次 5 秒，各连接不再追加等待。未结束的发送、RPC、任务、连接和在途帧继续持有归属及名额；实际任务结束后由有界资源回收任务 reap。确认失败保留凭据和脱敏诊断，后续回收可安全重试。

## 普通测试

在本目录使用项目 `.venv` 执行：

```powershell
.\.venv\Scripts\python.exe -B -m pytest -q -p no:cacheprovider --ignore=tests/test_j01_tcp.py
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

B3-1 按顺序验证编码与缓冲接口：

```powershell
.\.venv\Scripts\python.exe -m pytest -q tests/test_sse_encoder.py
.\.venv\Scripts\python.exe -m pytest -q tests/test_sse_buffer.py
.\.venv\Scripts\python.exe -m pytest -q
```

编码时间由测试显式提供，缓冲边界使用 fake monotonic，不使用真实网络或长时间 sleep。

B3-2 第一批定向测试：

```powershell
.\.venv\Scripts\python.exe -B -m pytest -q -p no:cacheprovider tests/test_j01.py tests/test_j01_http.py tests/test_execution_orchestrator.py tests/test_main.py tests/test_schemas.py
```

HTTP 错误测试使用测试内 ASGI 适配器和生产 P01Client 的 MockTransport；就绪门控、取消和 210 秒边界使用受控事件和 fake monotonic。未运行真实 Java、Uvicorn 或 SSE，不能视为正式 J01/真实传输验收。

B3-2 第二批定向与真实 TCP 验证：

```powershell
.\.venv\Scripts\python.exe -B -m pytest -q -p no:cacheprovider tests/test_sse_transport.py tests/test_j01_routes.py
.\.venv\Scripts\python.exe -B -m pytest -q -p no:cacheprovider --ignore=tests/test_j01_tcp.py
.\.venv\Scripts\python.exe -B -m pytest -q -p no:cacheprovider tests/test_j01_tcp.py
```

普通测试用受控 ASGI send、fake monotonic、事件和等待器验证真实发送阻塞的 4.999/5 秒边界、心跳预算、done/断连竞争及清理失败。TCP 测试真实启动两台 Uvicorn，仅绑定 127.0.0.1 自动分配端口：一台为受控 P01 测试服务，一台为正式 Agent 应用；使用真实 HTTPX 客户端验证多帧、中文/emoji 小块解码、首帧后断开和服务关闭。测试不写文件、不连接业务数据库/Redis/Milvus，不代表真实 Java Grant、Finish 或 V15-B5 全链路验收。真实网络难以稳定制造的慢消费者边界由受控 ASGI 测试覆盖。
