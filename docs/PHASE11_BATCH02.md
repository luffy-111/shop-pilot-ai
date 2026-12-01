# Phase 11 Batch 02 统一语义理解与自动意图路由

## 基线与范围

实施基线为 `main` 的 `2b5e488f6d4175ebb4d01cb1370f31e186e8604b`。开工时本地 `origin/main` 与 HEAD 一致，工作区及暂存区为空。负责人批准以前轮对话中的 Batch 01 源码审查报告和已提交的 [Phase 11 总计划](PHASE11_AGENT_PLAN.md) 作为设计基线。Batch 01 专项报告尚未单独提交 Git，其审查期间 Git 跟踪引用变动仍待确认。

Phase 10 工程阶段保持 `CLOSED`，生产启用保持 `NOT_READY`。Batch 02 支持离线验证无前缀单知识问答。混合任务只记录分类后的分项目标枚举并拒绝派发。澄清候选沿用失败契约。多轮上下文、主动澄清交互和混合工具执行继续待后续设计。

## 接入与批准

- 默认模式仍为 `rules`。原 `llm` 模式继续使用 Structured Intent v2。仅在隔离环境配套设置 Java `execution.agent.semantic-mode=unified` 和 Python `J01_SEMANTIC_MODE=unified` 时使用 v3。统一模式要求 Real Worker，双方以 `p11-unified-v1` 协商内部 SSE，版本不匹配直接拒绝。公开 V15、索引 Schema、原有知识开关和重排默认保持。
- v3 复用 v2 的限定、目标、交付、片段声明和 Unicode 码点半开区间。模型提取多个目标，程序派生混合分类。严格解码拒绝超限、非法 JSON、重复键、未知字段、错误版本或原文坐标和归属不符。经营及问候候选继续经过 v2 审批、覆盖与时间解析规则。
- 单知识候选须由独立 REVIEW 确认。两个候选均须覆盖同一完整的原文片段。多个实质片段、资料限定或交付要求、可识别的经营指标或日期证据、缺少知识 Grant、校验不一致均不派发工具。本批保守限制为单片段完整问题，由得到批准的原始 USER 全文构成查询，首尾多余空白不归一化。模型工具建议须提交相同查询。
- Router 仅接受绑定当前 P01 身份和执行的批准值，并复核相应动作。统一理解、独立审核和 Agent 调用共享原执行预算、一个 Provider 和原 Registry 租约。显式 `知识库：` 与 `知识库:` 继续按旧前缀流程与旧证据签名执行。

## 双端知识证明

新版知识报告带 `proof_version=2`，仅在 `p11-unified-v1` 下有效。有证据成功先记录无工具的 INTERPRET、REVIEW，再依旧知识路径记录一次查询工具提议及至多一次引用选择。语义失败保留实际执行阶段，不携带有效业务证据。混合、歧义、非法模型输出和超时不切换能力。

HMAC 域为 `shoppilot.knowledge-finish.v2`。以原长度前缀格式按顺序绑定 request ID、执行 ID、会话 ID、商家 ID、用户 ID、`knowledge.candidates.validate`、`KNOWLEDGE_QA`、工具调用 ID、查询原文及引用序列。查询与数据库中锁定的无前缀 USER 原文完全相等。Java 使用可信执行身份计算 HMAC，并复核实时 Grant、商家、READY、索引配置、索引尝试和来源标识。旧版省略 `proof_version`，保留原签名域及原前缀绑定。

检索继续走已有 Qdrant、Embedding、RRF、重排配置、P05、来源 HMAC 和 `bounded_quotes`。无证据返回 Java 固定说明。ASSISTANT、来源及执行终态提交后才允许公开 SSE 发布。COMMIT UNKNOWN 继续独立核验事务结果。

## 验收范围

门禁运行于生产代码修改前。Provider 生命周期、Registry、编排、SSE、应用关闭和相关语义执行共 196 项通过，退出码 0。离线测试包括不协作的读取、未确认关闭时的资源保留和取消后停止派发。真实模型关闭复验仍待专项批次。

双端通过同一个 Python 生成的合成 SSE 样本验证新版字段、UTF-8、签名和 Java Finish。Python 另经真实 Worker 及 J01 ASGI 验证无前缀问句、显式前缀、固定问候路径、授权和查询约束。Java 使用模拟事务和数据库 Mapper 验证原题、执行、商家、Grant、篡改、版本降级和提交状态。该离线证据不覆盖真实服务联合部署或真实 Qwen 的分类质量。

| 项目 | 本轮结果 |
|---|---|
| 实施 | PASS |
| Provider 生命周期门禁 | 196/196 |
| Python 新路径及跨语言 SSE 样本定向 | 35/35 |
| Python 全量 | 4673/4673 |
| Java 证据、Finish、提交确认及发布定向 | 238/238 |
| Java 普通全量 | 2292/2292 |
| Ruff | 本批变更文件通过 |
| 严格 mypy | 7 个语义模块通过。其余改动生产模块的扩展比较为 133 → 133，新增 0 |
| 依赖锁 | `uv lock --check --offline` 通过，`uv.lock` SHA-256 与开工相同 |
| 真实隔离部署联调 | NOT_RUN |
| 真实 Qwen | NOT_RUN，真实模型请求为零 |

离线 Python 与 Java 测试均使用合成数据。Java 普通全量使用仓库要求的 JVM HTTP 禁止自动重试参数，保留首次漏传参数的失败日志与 JUnit。后续须继续验证真实关闭、自然语言指标与路由质量、实库事务和 APIFox；本轮保持功能非默认启用。

原始命令、退出码、日志、JUnit 与 SHA-256 归档于本机临时目录 `shoppilot-p11b02-55fdd3a7`。
