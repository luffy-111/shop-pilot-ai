# b3-4-semantic-v1 内部 SSE 契约

服务端默认使用 Part 4。Java 设置 `execution.agent.semantic-mode=llm`，Python 设置 `J01_SEMANTIC_MODE=llm` 后启用 Part 5。仅 `real` Worker 支持 `llm`。非法配置在启动时拒绝。公开请求不参与选择。

Mock 请求没有内部 SSE profile，响应也不得携带 profile。Part 4 请求维持旧格式，响应仍使用 `X-ShopPilot-Internal-SSE: b3-3`。Part 5 的 J01 请求和成功响应都必须携带唯一 `X-ShopPilot-Internal-SSE: b3-4-semantic-v1`。服务身份验证后、P01 与执行开始前拒绝不匹配的请求。Java 只解析已配置并核对过的响应 profile。禁止单次执行自动降级。

新 profile 的每条模型用量追加必填 `stage`，取值 `INTERPRET`、`REVIEW` 或 `AGENT`。调用序号从 1 连续，调用 ID 唯一。各阶段共享 180 秒执行期限、最多 6 次模型调用、5 次工具调用和每次最多 60 秒的模型预算。Token 汇总与未知用量沿用 B3-3。

成功历史必须为一次成功的 `INTERPRET stop`、一次成功的 `REVIEW stop`，然后是零或多次 `AGENT tool_calls` 和一次最终成功的 `AGENT stop`。问候走第三次 `AGENT stop`，无工具引用，只发布固定问候。销售须有已验证工具证据。失败历史允许空列表或真实前缀。只有成功且结束原因匹配的前一调用能继续，末次可以失败、中断、因语义拒绝停在成功的 `stop`，或因工具失败停在 `tool_calls`。语义报告即使失败也不允许正数业务工具提议，意外模型工具帧以真实结束原因和失败结果记录。所有工具引用必须关联合法 `AGENT`。

阶段信息通过内部模型报告传送，由 Python 编码器、Java Reader 及 Finish 核验。持久化继续使用原用量 JSON 投影和 Token 汇总，公开 V15/V14/V16、Start、Grant、V003、回执验证及提交后发布契约保持。阶段结构只能证明内部报告顺序与归属。

执行被硬截止或断流且未能交付完整合法终帧时，Java 沿既有收敛路径结束。此时终帧用量不可用，不能推断模型未被调用或用量为零。

不支持、澄清和语义冲突使用 `PARAM_INVALID`，缺权限使用 `EXECUTION_SCOPE_DENIED`，供应商故障或非法候选使用 `MODEL_CALL_FAILED`。Provider 超时和整轮期限分别用 `MODEL_TIMEOUT` 和 `AGENT_TIMEOUT`。原取消、中断和关闭确认路径保持。
