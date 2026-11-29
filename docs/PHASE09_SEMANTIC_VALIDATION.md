# Phase 09 Part 5 Batch 03 语义理解与验证

## 接口与调用顺序

`SemanticValidator.evaluate(context, binding, session)` 接收调用方已核验的 P01 上下文。`ExecutionBinding` 必须来自预期执行，分别绑定执行、会话、请求、用户和商家。`SemanticModelSession` 由调用方注入，两次抽取共用同一会话。

1. `SemanticInterpreter` 发送固定系统指令、候选契约和本轮原文。完整收到 SSE `[DONE]` 且实际结束原因为 `stop` 后，通过 Batch 02 的入口严格解码并定位证据。
2. 检查候选的结构、权限和可执行性。明确不支持、需澄清、无销售授权或不可用的候选可以直接返回拒绝决定。
3. `SemanticReviewer` 使用独立指令从同一原文重新抽取，输入不包含第一份候选。两份候选都经过严格解码和证据定位。
4. Validator 对比意图、指标集合、类型化时间、限定的类别、极性、所指对象及澄清原因。对无关标点、字段顺序和不改变筛选对象的引用边界差异容忍。随后检查原文中的遗漏和冲突、核对显式日期端点。
5. Temporal Resolver 使用 P01 `server_time` 计算实际区间。确认预算仍有效后，返回不可变的 `ApprovedSales`、`ApprovedGreeting` 或带稳定分类和原因的 `RejectedIntent`。

批准对象由应用在内存中构造，保留可信执行绑定。模型候选不会提供租户、工具地址、Grant 或执行结果。生产 Worker、工具路由和内部 SSE 的接入属于 Batch 04。

## Provider 结构化输出

`StructuredOutputMode.JSON_SCHEMA` 为默认值，`JSON_OBJECT` 需要显式选择。同一次调用不会改变模式，无自动重试或降级。语义请求禁止工具定义和部分正文回调，结构化文本在流读取时受 8 KiB UTF-8 限制。

固定候选模型的 JSON Schema 会投影为供应商请求对象。投影内联 `$ref`，移除 `$defs`、标题、判别器和长度、数值、正则等约束。以单值枚举表达常量，以 `anyOf` 表达互斥时间分支和可空字段。对象仍要求完整属性并禁止未知字段。Batch 02 的严格本地限制全量执行。真实端点对流式 Schema 和思考模式组合的兼容性留待 Batch 06。 [千问 Chat API](https://platform.qianwenai.com/docs/api-reference/chat/openai-chat)

## 预算和资源

`ProviderSemanticSession` 使用调用方提供的 `ExecutionModelBudget` 和现有 QwenProvider。外层为每次调用分配同一执行的连续编号，提供剩余时间，并接收含阶段、真实结束原因、Token、结果和耗时的记录。调用预算、连接所有权和资源关闭均留在既有执行边界。取消向上抛出，超时或耗尽预算后不批准，也不启动下一次调用。模型读取成功与候选协议验证失败可以同时成立，记录保留原始 `stop`。

## 限制

原文局部检测用于发现已知错误，如漏掉工作日、误将利润当销售额、未保留商品或商家范围、错取明确的日期端点。销售输入无需匹配整句语法。当前工具只覆盖连续区间内的销售额和已支付订单数，其他指标及不能表达的筛选、比较和展示限定一律拒绝。

未列出的同义表达可能漏检，带否定或讨论性语境的词也可能被保守拒绝。证据定位只能证明字面片段存在，两次使用同一模型仍可能产生相关错误。有限对抗测试不保证任意自然语言解释正确。Batch 05 将通过独立评估集分别衡量错误批准和误拒。
