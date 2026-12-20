# Phase 12 Lite-03-R1 模型费用安全约束实施报告

2026-12-20（上海） · 分支 `fix/phase12-lite-03-cost-bound` · 仅供审查

**离线实现与真实计费分开验收。** 当前真实 Demo Chat 请求在建立模型调用前被拒绝，知识检索也必须先通过这一步。没有开放付费出口。普通商家继续使用原有 Provider 协议。本轮未改变接口字段、执行授权机制、预算表或持久化事务。未访问 OCI，未调用真实模型，未执行真实索引或 Lite-04。原始审计全文附后，涉及代码现状的描述以本节为准。

## 1. 版本与候选费用

[PR #8](https://github.com/luffy-111/shop-pilot-ai/pull/8) 已合并，本地 main 已快进到 `60f5518f47b6b4cff538285dd278282cc4d6cf15`，合并前后 Quick #23、Offline #24 均成功。保护检查点及标签与附录一致。

本轮重新核对 [DeepSeek 价格](https://api-docs.deepseek.com/zh-cn/quick_start/pricing/)、[Chat Completions](https://api-docs.deepseek.com/zh-cn/api/create-chat-completion/) 与 [千问向量目录价](https://platform.qianwenai.com/docs/models/text-embedding-v4)。以人民币每百万 Token 为单位，取 deepseek-flash 高峰缓存未命中输入 2、输出 8，以及千问北京地域实时 text-embedding-v4 输入 0.5。禁用 Thinking、重排、替代厂商及额外付费工具，不计折扣。供应商别名、地域、模板、计费规则变化须重新审查。

| 计算项 | 精确计算 | 候选预留 |
|---|---|---:|
| 单次 Chat | (32768 × 2 + 512 × 8) / 10000 = 6.9632 分 | 7 分 |
| 单条向量 | 8192 / 20000 = 0.4096 分 | 1 分 |
| 单次执行 | 4 × 7 + 1 | 29 分 |
| 每日八次 | 8 × 29 | 232 分 |

仅当输入、全部输出、总调用次数和价格均满足前提，实际最坏费用才不超过 29 分。每次最多 2 个业务工具，期限 45 秒，并发 2，每日最多 8 问、100 个 Chat 名额和 500 分。八次共预留 32 个 Chat 名额。候选费率并未写入生产配置，历史 10/5 仍可用于更高预留的隔离夹具。默认身份保持 0/0，未绑定不会要求配置 Demo 费率。

## 2. 实现与复核

### C01 完整请求

[Provider](../agent-python/app/clients/qwen_provider.py) 在 SDK 完成结构化 Schema 适配和 JSON 序列化后，使用现有 HTTPX 请求 hook 检查最终实体。上限为 32768 **字节**，包括消息、工具、Schema、控制参数和客户端 JSON 封装。等于上限可通过，多一个字节直接拒绝，不删减用户语义。请求头、TLS 以及服务端模板不计入实体字节。局部 1024 预检和知识引用字节限制继续保留。

- INPUT_REQUEST_GUARD = PASS
- INPUT_TOKEN_HARD_BOUND = BLOCKED

官方文本 tokenizer 尚不能证明服务端完整模板计费。客户端返回后检查 prompt_tokens 超限可中止后续使用，不能撤销已产生的费用。

### C02 输出和传输

[AgentWorker](../agent-python/app/workers/agent_worker.py) 从已授权的 P01 识别 Demo，对单次执行的 Provider 绑定候选规则。只接受 DeepSeek 官方地址、deepseek-flash、显式关闭 Thinking、无思考预算、512 上限和明确注入的 httpx2.MockTransport。真实网络客户端或不匹配配置直接拒绝。没有通过环境变量放行真实模型的开关。

MockTransport 捕获的 Demo 请求仅带 max_tokens=512。普通商家继续传 max_completion_tokens。未推断旧字段一定失效。所有现有 Chat 使用流式请求。拒绝非空推理内容、非零推理 Token 报告或已报告的输入输出超限。未独立证明服务端如何统计工具参数、JSON 和隐藏推理。供应商验收仍待授权。

### C03 共享计数、重复派发及边界

- [AgentExecutionService](../backend-java/src/main/java/com/shoppilot/backend/service/AgentExecutionService.java) 在 Start 时查询并锁定已有请求。同一 client_request_id 的重放返回已有执行冲突或内容冲突，不重新分配。新请求另行预留。AgentExecutionRuntime 经 claimDispatch 才派发，AgentStreamClient 单次 sendAsync，AgentClientConfig 校验 Java HTTP 重试策略。恢复路径不重发。
- Java 授权校验绑定商家、用户、会话、请求、执行、时间与状态。DemoPolicy.limits 按商家、用户和执行读取预留，P01 仅传 chats/tools。Python 的 Demo 上限收紧至 4/2。语义会话和主模型共用 _Run.claim_model_call，检查取消与剩余时间后同步认领，错误、超时不返还。SDK max_retries=0，无独立付费 fallback。
- 同一进程的登记表防重。定向回归含 100 个重复派发只创建一个协调器和一次 P01、200 次争用只准入一次。新的登记表仍须通过 P01，模拟旧 Grant 被撤销后拒绝，不进入 Worker。Java 端授权失效与恢复撤销另有定向测试。历史进程级证据见 [Lite-02](PHASE12_LITE_ACCEPTANCE_02_REPORT.md)。本轮没有重做操作系统级强杀。
- **适用条件**为现有受信 Java 单次派发且链路不自动重放。未发现通过正常 Start 和恢复流程重复派发的路径，未另建账本。进程内计数无法证明两个独立 Worker 收到同一个仍有效的内部请求时共用次数。P01 验证不等同于一次性消费。在开放真实流量或引入跨进程重试前，须核验代理与调度拓扑。若将来允许重复投递，优先在原执行授权处做一次性原子派发认领。取消前已送出的请求一律按全额预留。

### C04 知识检索

[DemoLimits](../agent-python/app/schemas.py) 使用不进入序列化的私有标记，同一执行共享的 P01 在[检索出站前](../agent-python/app/knowledge/retrieval.py)只允许一次同步认领，失败也消耗额度。单条 query，最多 800 个 Unicode 码点，拒绝非法控制字符和代理码点。向量接口只发一条 text-embedding-v4、1024 维输入。无自动重试，混合检索复用向量，P05 回查不消耗额外向量。即使配置了重排器，Demo 也跳过重排。普通商家仍可重排。上传和重建索引沿用 Java 白名单拒绝。

[官方向量接口](https://platform.qianwenai.com/docs/api-reference/text-embedding/openai-embedding) 每条最多 8192 Token。800 码点是本地工程边界，尚无供应商精确预分词证明。当前 Demo 问答必须先经 Chat 完成检索工具选择，真实传输在该步骤之前被拒，故不会到达真实向量服务。直接索引作业不属于本次用户问答，未运行。未来如有绕过 Chat 的新增检索入口，必须另行约束。

### C05 配置一致性

[DemoPolicy](../backend-java/src/main/java/com/shoppilot/backend/service/DemoPolicy.java) 采用整数运算逐项上取整，绑定时拒绝缺失、负数、低于 7/1 的预留或高于批准范围的限额。先提升为 long 再乘，超大正数预留在每日准入检查被拒绝。费用下限仅对应候选模型。日预算原事务以同一 now 取上海日期，按商家锁检查 S ≤ dailyFen − reserveFen 后插入。开始于午夜前的执行不会因跨日重新记账。每日预留控制与供应商按出账日统计的实际扣款是两种口径。

## 3. 测试与失败记录

- 新增测试先复现缺少 bind_demo 与 Java 接受低额配置。首次运行还发现新测试夹具缺少并发查询返回值，已补齐。初版只核对归一化推理计数，缺失总输出时会忽略单独的推理计数，已改在原始用量解析时拒绝并复跑。
- Python 定向 484 项通过。用项目虚拟环境在 agent-python 目录执行 `python -B -m pytest -q -p no:cacheprovider tests/test_demo_cost.py tests/test_knowledge_answering.py tests/test_agent_worker.py tests/test_qwen_provider.py tests/test_knowledge_retrieval.py tests/test_knowledge_reranking.py tests/test_execution_registry.py tests/test_execution_orchestrator.py tests/test_v1_1_batch02_catalog_tools.py`。覆盖中文、英文、Emoji、系统和历史消息、工具结果与 Schema、RAG 片段、结构化 JSON 适配后的 32768/32769 字节、异常用量、未经批准配置与网络传输拒绝。
- 真实 SDK + MockTransport 捕获 INTERPRET、REVIEW、工具选择、总结 4 请求，均为 max_tokens=512 且 Thinking 关闭。模拟 503、读取超时各占一个名额，后续两次成功，第五次未到传输层。20 个并发认领仅 4 次成功。取消中的任务认领为 0。知识问答用例开启全局重排，Demo 仅一次向量、零重排。并发两次检索的首次 503 后无重发，超长问句未发送，普通商家重排回归保留。
- Java 定向 249 项通过。DemoPolicyTests、AgentExecutionRuntimeTests、ExecutionGrantServiceTests、AgentExecutionServiceTests、ExecutionRecoveryServiceTests、AgentStreamClientTests、AgentClientConfigTests。新增 471+29、472+29 分边界、跨上海午夜、极大整数、关闭状态及低额配置测试。既有测试覆盖上传和重新索引拒绝。
- 首轮 Offline 禁用 pytest 插件自动加载，新增测试的异步标记无法运行。用相同环境复现后改用项目已有 run_async，未安装插件、未扩大跳过范围。禁用自动加载后定向复跑 484 项通过。

首轮 Offline 的 20 个异步测试未运行成功，其他套件通过。修复测试入口后，依次使用 `pwsh -NoProfile -File scripts/check.ps1 -Suite Quick`、Contracts、Offline 完整复跑。

| 复跑 | Python | TCP | Java | 前端 | 结论 |
|---|---:|---:|---:|---|---|
| Quick | 223 | — | 36 | 12 | PASS |
| Contracts | 111 | — | 14 | — | PASS |
| Offline | 5166 | 15 | 2531 | 12 及构建 | PASS，206.37 秒 |

套件相互重叠。保留附录列明的 6 KNOWN 与 2 OBSERVE。原始日志位于本地忽略目录 runtime-data 下的 lite03-py.log、lite03-java-final.log、lite03-Offline.log（首轮）、lite03-final-{Quick,Contracts,Offline}.log。未改变冻结集、断言或跳过规则。

**LITE_03_IMPLEMENTATION = READY_FOR_REVIEW**（离线范围）。**PROVIDER_BILLING_ACCEPTANCE = PENDING**。真实供应商计费证明未完成，禁止据此开放 Demo。

## 4. 文件与下一步

本次变更路径如下。

- [agent-python/app/clients/qwen_provider.py](../agent-python/app/clients/qwen_provider.py)
- [agent-python/app/knowledge/retrieval.py](../agent-python/app/knowledge/retrieval.py)
- [agent-python/app/schemas.py](../agent-python/app/schemas.py)
- [agent-python/app/workers/agent_worker.py](../agent-python/app/workers/agent_worker.py)
- [agent-python/tests/lite02_peer.py](../agent-python/tests/lite02_peer.py)
- [agent-python/tests/phase09_j01_peer.py](../agent-python/tests/phase09_j01_peer.py)
- [agent-python/tests/test_agent_worker.py](../agent-python/tests/test_agent_worker.py)
- [agent-python/tests/test_demo_cost.py](../agent-python/tests/test_demo_cost.py)
- [agent-python/tests/test_execution_orchestrator.py](../agent-python/tests/test_execution_orchestrator.py)
- [agent-python/tests/test_knowledge_answering.py](../agent-python/tests/test_knowledge_answering.py)
- [agent-python/tests/test_knowledge_retrieval.py](../agent-python/tests/test_knowledge_retrieval.py)
- [agent-python/tests/test_v1_1_batch02_catalog_tools.py](../agent-python/tests/test_v1_1_batch02_catalog_tools.py)
- [backend-java/src/main/java/com/shoppilot/backend/service/DemoPolicy.java](../backend-java/src/main/java/com/shoppilot/backend/service/DemoPolicy.java)
- [backend-java/src/test/java/com/shoppilot/backend/service/DemoPolicyTests.java](../backend-java/src/test/java/com/shoppilot/backend/service/DemoPolicyTests.java)
- [docs/CURRENT_PROJECT_HANDOFF.md](../docs/CURRENT_PROJECT_HANDOFF.md)
- [docs/PHASE12_LITE.md](../docs/PHASE12_LITE.md)
- [docs/PHASE12_LITE_COST_BOUND_REPORT.md](../docs/PHASE12_LITE_COST_BOUND_REPORT.md)

切换至真实传输前必须单独批准模型、区域、单次及累计费用上限和允许出站的内容。还需验证 DeepSeek 完整模板计数与工具参数、服务端生成和推理限制、向量分词、出账精度、网关重试及多 Worker 拓扑。不可只改环境变量、替换传输或放宽预留绕开门禁。六篇文档索引、真实 Agent/RAG、生产 V005、账号、前端入口及部署均未执行。未进行浏览器测试。原始 Acceptance 01 的 NOT_PASS 保留。

---

## 附录 A · 静态审计原稿（实施前）

以下内容保留原审计当时的版本、状态、未执行记录和 NOT_READY 结论。R1 的实施结果见上文。


2026-12-20（上海） · 仅审计 · PHASE12_LITE_03 = NOT_READY

负责人已暂停代码修改。本报告独立于工作树，未实施关闭逻辑。当前无法核准真实 Demo Chat 或 RAG 上线。冻结额度保持不变。所有推导均为人民币公开目录价下的条件计算，未调用供应商或访问生产服务。

### 1. 基线

[PR #8](https://github.com/luffy-111/shop-pilot-ai/pull/8) 已合并。origin/main 为 `60f5518f47b6b4cff538285dd278282cc4d6cf15`，两个父提交为 `9ca56d20b09e256cdbea9d61dbaed21bbffc085b` 和 `3c5f1efef8ac503764504809c8458ee7132c7c58`。本地仍处于 fix/phase12-lite-02-acceptance，HEAD 为第二父提交，和合并提交文件树无差异。本地 main 仍为第一父提交。已 fetch，未切换或快进。保护分支 fix/phase12-demo-execution-terminality 保持 70cd89167c2265aa20ff3b43687fbe39f64e3db9，v1.1.0 保持 cd6f2fb55508e955a7dd1260787baf2ac1c7df9b。

[Quick #23](https://github.com/luffy-111/shop-pilot-ai/actions/runs/50608620354) 与 [Offline #24 日志](https://github.com/luffy-111/shop-pilot-ai/actions/runs/50609241357/job/156161586338) 通过。后者 Python 5142、TCP 15、Java 2529、前端 12、构建通过。保留 KNOWN R01-on、R03-on、R06-on、R06-off、R09-on、R10-on，OBSERVE K06、K07。仅作为合并基线。

### 2. 实际出站矩阵

[源码快照](https://github.com/luffy-111/shop-pilot-ai/tree/60f5518f47b6b4cff538285dd278282cc4d6cf15)。以下 Python 路径相对 agent-python/app，Java 路径相对 backend-java/src/main/java/com/shoppilot/backend。

根据 docs/CURRENT_PROJECT_HANDOFF.md:53–57 的历史发布记录，C 表示 DeepSeek deepseek-flash，Thinking 关闭。仓库默认值另见 core/llm_settings.py，默认厂商为千问 qwen3.7-plus，模型、URL、思考及输出配置可变。不能把历史生产模型当成所有 Demo 实例的强制约束。以下 C 路径均为计费 Chat，输出配置默认 512，使用流式 SDK、关闭 SDK 自动重试和 HTTP 跟随跳转。未发现 Demo 的独立非流式付费出口。

| 路径 | Provider / 模型 | 计费及计数 | 输入限制 | 输出与重试 |
|---|---|---|---|---|
| 本地规则、快速回复 | 无 | 本地 0 次，Java 仍全额预留 | 无外发 | 无 |
| 分类、INTERPRET、REVIEW、结构化规划 | C | 每次 session.complete 都先认领共享次数 | 部分可信上下文有 1024 预检，其他无统一硬界 | 512 配置，重试 0 |
| 主决策、生成工具参数 | C | 每次 _complete 先认领 | System、问题、Schema 合并后缺完整门禁 | 同上 |
| 历史投影、系统提示、工具 Schema、工具结果 | 本地构建后随 C 出站 | 随相应输入计费，无独立调用 | 可信投影局部 8 KiB，其他路径不同 | 无独立输出 |
| 工具后总结及追加回合 | C | 共享计数，每轮重领 | 工具回执、前文及可能的推理内容回填 | 512 配置，重试 0 |
| 知识工具选择、引用编号回答 | C | 显式知识路径至多两次，自动路由另消耗共享规划次数 | 问句 800 码点，部分消息 16 KiB | 512 配置，重试 0 |
| 检索问句和改写 | 本地或已批准的规划结果 | 未见独立改写模型 | 问句上限同上 | 无独立重试 |
| 在线向量 | 千问 text-embedding-v4 | 每次检索 1 条，未进入 Chat 计数 | 800 码点，接口每条 8192 Token | 1024 维，未见应用重试 |
| 混合检索、授权回查 | 本地稀疏编码、Qdrant、Java P05 | 无新增模型费，混合共用同一向量 | 商家及来源核验 | 无额外 Chat |
| 重排 | 千问 qwen3-rerank | 历史关闭，开启且有候选时可能计费，未计入 Chat | 至多 16 个候选 | 未见自动重试，Demo 未强制禁用 |
| 上传、索引、重新索引 | 千问 text-embedding-v4 | INDEX 独立计费，Demo API 白名单拒绝写入 | 每批最多 8 条，每条 800 码点 | 独立作业，不计访客预留 |
| Fallback、取消、超时 | 原请求所属模型 | 未见备用厂商重发。已发出请求按完整上界计 | 本地取消无法证明远端停止 | 无退款，不把断流当限额 |

关键依据为 main.py:70、workers/agent_worker.py:148–153、225–285、363–411、491–505、553–617，semantics/model_session.py:72–99，semantics/{catalog_router,interpreter,typed_runtime,trusted_context}.py，clients/qwen_provider.py:478–495、675–741，knowledge/{http,indexing,retrieval,reranking,answering}.py。clients/qwen_smoke.py 为独立诊断入口，未在 Demo 请求图中发现调用。

### 3. 官方价格与合同边界

查询日期 2026-12-20。价格单位为元人民币 / 百万 Token，不使用优惠或赠送额度。

- [DeepSeek 模型与价格](https://api-docs.deepseek.com/zh-cn/quick_start/pricing/) 列出 deepseek-flash 对应 DeepSeek-V4.1-Flash-1214。高峰缓存命中 0.04、未命中 2、输出 8。空闲分别 0.02、1、4。按全未命中和高峰 2/8 核算。模型别名会更新，需随版本和价格复审。独立搜索、文件、图片等不在当前出站合同内。
- [DeepSeek Chat Completions](https://api-docs.deepseek.com/zh-cn/api/create-chat-completion/) 列明 max_tokens 约束生成长度，最大 393216。Thinking 默认开启，不能根据本地可见字符推算推理费用。未查到可用于本项目的独立推理折扣保证。应将所有计费输出统一按 8 计，显式关闭 Thinking，并确认工具参数、结构化 JSON 和推理 Token 均受上限约束。
- [DeepSeek Token 用量计算](https://api-docs.deepseek.com/zh-cn/quick_start/token_usage/) 提供文本 tokenizer。没有找到其与当前供应商完整消息模板、工具转换、隐藏封装逐 Token 一致的保证。未下载安装。
- [千问模型页](https://platform.qianwenai.com/docs/models/text-embedding-v4)、[千问向量 API](https://platform.qianwenai.com/docs/api-reference/text-embedding/openai-embedding) 和 [FAQ](https://platform.qianwenai.com/docs/resources/faq-embedding-reranking) 对应项目 maas.qianwenaiapi.com 接口。华北 2 北京实时文本输入 0.5，按输入计费。Batch File 0.25 不采用。未依赖缓存、免费额度、区域优惠。账号实际地域和账单未验证，不套用到其他区域。
- qwen3-rerank 及备用 Chat 模型不在候选许可范围。未核准它们的预算，不能按零费用放行。

### 4. 核心风险

1. **输入缺少完整硬界。** trusted_context.py:632–635 采用角色与内容 UTF-8 长度加 32，局部模型调用还有返回后 usage 复核。字节限制能控制资源体积，无法保证供应商计费后的 Token。中文、Emoji、组合字符、转义、角色分隔及服务端注入模板都应纳入验证。DeepSeek 的结构化输出适配还会把 Schema 注入系统消息。应在最终请求形成后检查，无法证明时拒绝，不静默截断。
2. **输出参数合同未闭合。** qwen_provider.py:711 使用 max_completion_tokens，官方页面列出 max_tokens。仅从文档无法断定现有别名无效，也无法证明它在所有路径强制生效。2 MiB 响应限制及推理字节限制发生在接收端，不能控制服务端费用。
3. **计数作用域是一次 Worker 运行。** Java AgentContextService:38–55 校验 Grant 和执行归属，DemoPolicy.limits 按商家、用户和执行读取预留。P01 携带 chats/tools，可信上下文继承 P01。_Run.remaining 先核验取消、登记和期限，单事件循环内检查与递增之间无 await。默认第 4 次可认领，第 5 次拒绝。失败不递减。配置及 Python schema 允许最高 6 次。execution/execution_registry.py:176–182 具有进程内防重，尚无跨进程重复派发共用消耗的证明。未证明存在实际重复派发。取消和最后一次出站之间的竞态未专项验证。
4. **RAG 缺独立费用闸门。** 当前一次知识路径执行一次 search，_recall 发送单条向量，revalidate 不重新向量化。检索对象未看到按执行强制唯一请求的额度检查。knowledge/http.py:155 与 retrieval.py:261–273 允许全局启用重排。必须在出站前对 Demo 强制禁用或另行核价。
5. **金额配置仅校验基础范围。** DemoPolicy 构造器未核对供应商、价格版本、Token 上限或检索次数与金额的匹配关系。正整数 1 分可以通过基础校验，不代表能覆盖模型费用。双 ID 为零默认禁用的保护应保留。

### 5. 可复算的费用边界

设 I 为已证明的每次全量输入上限，O 为全部计费输出上限，E 为单次向量输入上限，N 为最大向量请求次数。价格固定为上述地区和模型。以下金额均向上取整到分，每项独立取整。ceilDiv(a,b) 仅用于非负整数，建议采用商加非零余数标志并检查乘法溢出。

- chatFen 最小值为 ceilDiv(2 × I + 8 × O, 10000)。
- retrievalFen 最小值为 N × ceilDiv(E, 20000)，前提是没有重排和其他付费检索。
- reserveFen = 4 × chatFen + retrievalFen。只有在各上限均被实际强制执行时才能推出 actualWorstCaseFen ≤ reserveFen。
- **条件算例**。若 I = 32768、O = 512、N = 1、E = 8192，单次 Chat 为 6.9632 分，取 7 分。向量为 0.4096 分，取 1 分。单次预留 29 分，8 次 232 分，32 个 Chat 名额。此为候选分析，未证明 I、O 和 N，禁止直接启用。
- **反向求证**。若要保留 8 问且检索预留 1 分，每次最多预留 62 分，则 chatFen 最多 15 分。假定 O = 512，须证明 I ≤ 72952。沿用过去隔离测试 10/5 参数则须证明 I ≤ 47952。过去 45 分预留记录没有证明这一点。
- **最宽合同压力测试**。官方标注 1M 上下文。按 1048576 作宽口径，保守地把全部容量当输入并另加 512 输出，单次 210.1248 分，向上取 211 分，4 次加检索为 845 分。即使按十进制 1000000 算也需 805 分。这里故意放宽输入与输出共享上下文的约束，并假设输出已受控。它说明仅靠公开大上下文不能证明 500 分足够，不代表实际请求一定会花费该金额。

### 6. 日预算和配置

service/AgentExecutionService.java:116、154、161 及 service/DemoPolicy.java:63–105 在执行事务中锁定唯一 Demo 商家，按绑定商家、用户、上海日期汇总预留。若已有总额 S ≤ dailyFen − reserveFen 才允许本次写入，写入后 S + reserveFen ≤ dailyFen。前提是所有写入走相同事务及商家锁，身份配置稳定，无跨实例配置漂移。当前乘法已先转 long，现有非负 int 费率和最多 6 次乘积在 long 范围内。未来扩大配置范围必须重做边界分析。

deadline 和 reserve 传入同一个 now。跨过上海午夜不移动旧预留，失败、超时、取消无返还，重放不应重复扣款。这是按启动日计的分配上限，不能直接推出按供应商账单日期汇总的金额上限。跨日和并发历史证据参见 docs/PHASE12_LITE_ACCEPTANCE_01_REPORT.md 与 docs/PHASE12_LITE_ACCEPTANCE_02_REPORT.md。后者实测六笔 270 分，均为 Fake Provider。

**当前建议**。保留未绑定 Demo 和入口关闭状态。未找到真实模型可直接采用的已验证金额。后续如恢复开发，应先获得供应商完整模板与输出限制合同或可验证的精确计数，再固化模型、URL、地区、Thinking 关闭、单次向量和禁用重排的约束。不能证明时仅阻止 Demo 付费路径，普通商家策略保持原样。这里未实施任何开关。

### 7. 验收与后续门槛

| 项目 | 状态 | 说明 |
|---|---|---|
| MAIN_SYNC | NOT_RUN | 已 fetch 并比对树，未快进 |
| PR_8_OFFLINE_CI | PASS | #24 |
| PROVIDER_PATH_AUDIT | PASS | 当前源码静态审计 |
| PROVIDER_PRICE_VERIFICATION | PASS | 限上述公开模型和地域的目录价 |
| INPUT_TOKEN_HARD_BOUND | BLOCKED | 全请求预计费不确定 |
| OUTPUT_TOKEN_HARD_BOUND | BLOCKED | 字段及计费输出覆盖待确认 |
| CHAT_CALL_LIMIT | BLOCKED | 单次运行有计数，完整执行级保障未证 |
| RETRY_AND_FALLBACK_BOUND | BLOCKED | SDK 重试关闭，取消、重放与跨进程边界未验证 |
| EMBEDDING_COST_BOUND | BLOCKED | 单请求可估算，按执行限次未强制 |
| RAG_COST_BOUND | BLOCKED | 重排开关及总调用边界 |
| RESERVATION_COST_PROOF | BLOCKED | 实际费用覆盖未证 |
| DAILY_BUDGET_BOUND | PASS | 仅固定身份和同一事务路径下的每日预留 |
| CONFIG_FAIL_CLOSED | FAIL | 静态检查发现启用后正数配置不校验成本匹配 |
| ORDINARY_MERCHANT_REGRESSION | NOT_RUN | 暂停开发 |
| JAVA_REGRESSION | NOT_RUN | 主干 CI 另列 |
| PYTHON_REGRESSION | NOT_RUN | 同上 |
| OFFLINE_REGRESSION | NOT_RUN | 同上 |
| PROJECT_HANDOFF | NOT_RUN | 未修改仓库交接 |
| REMOTE_BRANCH | NOT_RUN | 未创建分支或推送 |
| DRAFT_PR | NOT_RUN | 未创建 Lite-03 PR |
| PRODUCTION_UNCHANGED | PASS | 本轮无生产动作，未查询生产现场 |

待重新授权后补齐 Fake Provider 最终出站体边界、中文英文和 Unicode、历史与工具 Schema、超长回执和检索片段、等于和超限一单位、结构化输出和隐藏推理、4/5 次竞争、超时失败和取消、重放及多 Worker、检索重复、重排与写入拒绝、精确取整与溢出、错误配置、午夜和普通商家回归。若改动授权协议或预算持久化，才复用已批准的 Osaka 隔离库和 Redis。未进入 Lite-04。

仓库修改文件为 0。本报告为仓库外独立审计稿。无新增提交、PR、模型调用、数据库连接或生产变更。
