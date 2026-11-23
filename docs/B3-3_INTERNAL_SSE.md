# B3-3 内部 SSE 验证协议

默认路径为 MOCK。两端仅通过测试依赖注入选择真实验证路径。生产 J01 继续拒绝启用真实 Worker。Header、Query、Body 和 SSE 字段均不参与模式选择，模式错配直接拒绝。

真实验证路径的内部 HTTP 200 响应带有单值 `X-ShopPilot-Internal-SSE: b3-3`，Mock 响应不带该标记。Java 只用它核对预先选定的模式，禁止双值、缺失或意外标记。该内部响应标记不会进入公开 V15 响应。

保留 J01 的五个事件、公共关联字段、连续序号、严格 JSON、单帧 16,384 字节和自然 EOF 规则。Mock 的九字段终帧原样处理。真实验证路径使用相同的终帧外层和九字段结果对象，`resolved_context` 继续为 null。

## 真实终帧

- `model_usage` 最多六项。元素严格包含 `model_call_id`、`call_seq`、`provider`、`model`、`finish_reason`、`prompt_tokens`、`completion_tokens`、`outcome`、`proposed_tool_count`。ID 为小写规范 UUID，在本轮内唯一。序号从 1 连续递增。Provider 为 `qwen`。模型名称为响应中观察到的至多 128 个可打印字符，未知为 null。结束原因为 `stop`、`tool_calls`、`length`、`content_filter` 或 null。状态为 `SUCCEEDED`、`FAILED`、`INTERRUPTED`。提议数量为 0–64（Provider 的解析上限），未知为 null。执行仍最多发送五条工具引用。
- Token 是 0–9223372036854775807 的规范十进制字符串或 null。每项保留已知分项。两项汇总由两端独立计算，空数组或任意分项未知时两个汇总均为 null。所有已知值累加均检查溢出。顶层模型信息使用最后一个有实际模型名称的记录，无记录则两项为 null。
- `tool_calls` 最多五项。元素严格包含 `tool_call_id`、`tool_seq`、`tool_name`、`arguments`、`model_call_id`。ID 按 P02 原始 UTF-8 字节比较，长度 1–64 个 Unicode 字符。序号从 1 连续递增，模型引用顺序不回退。首版工具仅为 `get_sales_summary`，参数是规范 UTC 毫秒 `start_time`、`end_time` 和 `Asia/Shanghai` 的 `time_zone`。引用只记录进入 P02 HTTP 发送的请求。终帧没有自报状态、结果或逐日数据。
- 成功执行的每次模型调用均成功，最后一项是 `stop`。此前各调用为 `tool_calls`，提议数与关联引用数一致。单次成功模型调用必须观察到实际模型名和合法结束原因。失败执行允许保留已观察到的失败调用信息。真实验证模式不接受上游 `PARTIAL`。
- 结构匹配是对 Python Provider 报告的校验。Java 独立工具事实来自 `agent_tool_receipt`。完整成功终帧在自然 EOF 后与该执行的全部回执对账，按 `tool_seq` 比较 ID、名称和规范化参数。无回执、漏报、多报、失败或未确定回执均无法形成销售成功候选。查询只投影构造摘要所需字段。

## 公开输出和所有权

真实模式正文在 Receiver 内独占暂存，单片 4 KiB、单执行累计 64 KiB UTF-8。正文不进入公开队列或 `partialAnswer()`。真实文本暂存只在完整流收尾时供内部核验，并在成功或失败后丢弃。最后一条已核验销售回执产生 Java 摘要。无工具成功只接受 Java 固定文本「你好，我是 ShopPilot AI 经营助手。」且数据库回执为空。Java 从常量重新生成该文本。

核验读取使用原 execution deadline，决策锁外执行。D3 只选一次路径，后到核验不翻转已赢的中断。B3-3 只读初核仅生成内存候选。B3-4 的隔离真实 Finish 仍使用原会话和执行锁顺序，重新核对 V003 全部回执并独立生成最终正文。`model_call_id` 与 Provider 调用报告核对，V003 的权威工具身份仍由执行及工具调用绑定证明。助手消息、会话序号和终态一并提交，提交确认后才交付原公开 `delta` 和 `done` 帧。默认运行时仍接入 Mock。

整帧计入 SSE 封装、JSON 转义和分隔符。超限不截断报告或拆分终帧。真实结果也不携带隐藏推理、模型原始报文、Grant 或服务凭据。Python 的 ASGI 交接、Worker、P02、Provider、Java 连接和任务退出仍各自保留原关闭证据。
