# ShopPilot AI V1.1 — Agent 业务能力扩展与用户体验优化规划

## 1. 产品目标

在 ShopPilot AI V1 正式公网上线的基础上，V1.1 聚焦两大核心目标：

1. **用户体验与可观测性收敛（Batch 01）**：
   - 消除简单问候/能力介绍/感谢类对话的 3 次冗余模型调用，建立零 Provider 请求、受 Java 独立复核的快速路径。
   - 修复未开放能力（如“我的店铺现在有什么商品？”）误报 `PARAM_INVALID`（`请求参数不合法`）的问题，区分参数不合法、能力不支持、缺少业务参数与业务空数据。
   - 补齐 Java + Python 跨端 `execution_id` 关联的分阶段耗时结构化日志，支撑生产延迟归因。
2. **只读经营工具扩展（Batch 02）**：
   - 复用现有 P01 Grant、Java P02 工具执行、V003 `agent_tool_receipt` 与 Finish 复核安全架构，批量开放商品与订单只读 Agent 工具；严格依据真实数据库表结构决定库存类工具的准入条件。

## 2. V1 生产发布基线（保持 LIVE 不变）

- **生产域名**：`https://shop.wgqiang.com`
- **运行环境**：OCI Osaka ARM64 原生六服务（MySQL 8.0.46、Redis 7.0.15 DB 14、Qdrant 1.20.2、Python 3.11.13 Agent、Java 17 Spring Boot 4.1.2、Native Nginx `10.66.0.2:80`）
- **正式发布 Commit**：`5fbc533455b1e5b6ae5544ac0415839fd99ef9f9`
- **正式状态**：`RELEASE_GATE = PASS`、`PUBLIC_RELEASE = LIVE`、`V1_LIMITED_RELEASE = CLOSED`、`Phase 10 RAG = CLOSED`、`Runtime Recovery P1 = CLOSED`、`Phase 11 Stage 3 = OPEN`
- **生产开关基线**：Legacy 单轮语义（`J01_SEMANTIC_MODE=llm`、`SEMANTIC_PLAN_MODE=legacy`、`EXECUTION_AGENT_SEMANTICPLANMODE=legacy`）；`Typed v3`、多轮历史继承（`J01_CONTEXT_ENABLED=false`）、Hybrid Retrieval（`KNOWLEDGE_HYBRID_ENABLED=false`）、Reranker（`KNOWLEDGE_RERANK_ENABLED=false`）均保持关闭。

## 3. Agent 当前真实能力矩阵

> 以下严格区分真正的 Agent 工具与普通前端 REST CRUD 接口（`/api/v1/products`、`/api/v1/orders` 等普通 CRUD 不计入已实现 Agent 工具）。

| 能力/工具名称 | 当前状态 | 参数 Schema / 触发方式 | 注册与执行入口 | Java 业务/核验接口 | 权限与租户边界 | 支持语义模式 | 生产是否可达 | 已有测试证据 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `get_sales_summary` | **1. 已实现且生产可用** | `{start_time, end_time, time_zone:"Asia/Shanghai"}`（UTC 毫秒左闭右开） | `agent-python/app/workers/sales_summary_tool.py` → `AgentWorker._sales()` → `P02Client` | `POST /internal/v1/tools/sales-summary`（`SalesSummaryToolService` + V003 `agent_tool_receipt`） | `allowed_actions` 含 `sales.read`；`merchant_id` 源自可信 P01/Grant；Finish 锁定复核回执 | `rules`、`llm`（Legacy）、`unified`、`context`（Legacy/Typed v3） | **是** | `test_agent_worker.py`、`test_b3_worker_integration.py`、`SalesSummaryToolServiceTests`、`AgentToolEvidenceIT`、V1 真实公网前联验 |
| `search_store_knowledge`（显式 `知识库：` 前缀） | **1. 已实现且生产可用** | `{query: string}`（1–800 字符），用户输入以 `知识库：` 或 `知识库:` 开头 | `agent-python/app/knowledge/answering.py` → `AgentWorker._answer_knowledge()` → `DenseKnowledgeRetriever` | Qdrant `merchant_id` 硬过滤 + `POST /internal/v1/knowledge/candidates/validate`（P05）+ Finish HMAC 验签 | `allowed_actions` 含 `knowledge.candidates.validate`；双向租户隔离 + 文档 `READY` 校验 | `rules`、`llm`（Legacy）、`unified` | **是**（需 `知识库：` 前缀） | `test_knowledge_answering.py`、`test_knowledge_retrieval.py`、`KnowledgeIngestionHttpIT`、V1 真实 RAG 验收（6/6 Embedding） |
| 无前缀自动知识路由（`KNOWLEDGE_QA`） | **2. 已实现但未开放** | 自然语言自动意图分类为 `KNOWLEDGE_QA`（`proof_version=2`） | `SemanticValidator(version=3)` → `IntentRouter` → `AgentWorker._answer_knowledge()` | 同 P05 + Finish `v2` HMAC 验签 | 同 P05 租户隔离 + `knowledge.candidates.validate` | 仅 `J01_SEMANTIC_MODE=unified` | **否**（生产运行 `llm`） | `test_unified_intent.py`、`test_knowledge_sse_contract.py` |
| 多轮上下文与澄清（`/api/v2/chat/stream` + Typed v3） | **2. 已实现但未开放** | `TurnRequest`（`TURN`/`NEW_TOPIC`/`ANSWER`/`ABANDON`）+ `typed_turn_plan_v3` | `AgentWorker._answer_context()` → `evaluate_typed_turn()` / `evaluate_turn()` + `ContextSalesPermit` | `TurnContextService` + V004 四表 + `POST /internal/v1/tools/sales-summary/permit` | 绑定 `merchant_id`、`user_id`、`conversation_id`、`dispatch_attempt_id` | `J01_CONTEXT_ENABLED=true` + `SEMANTIC_PLAN_MODE=legacy\|typed` | **否**（默认关闭） | `test_phase11_typed_plan.py`、`test_phase11_typed_19_scenarios.py`、`TypedPlanVectorTests`、`TypedSalesTurnResolverTests` |
| `get_top_products` / `get_refund_summary` | **3. 仅存在设计** | 仅在 `FinishExecutionCommand.TOOLS` 预留了工具名白名单与快照校验字段 | 无 Python Tool Schema、无 P02 路由、无 V003 适配 | 仅存在普通前端统计接口 `/api/v1/analytics/top-products`、`/api/v1/analytics/refund-summary` | 尚未接入 Agent Grant / P02 / 回执 | 无 | **否** | 仅 `FinishExecutionCommand` 校验单测 |
| `list_products` / `get_product_detail` | **1. 已实现且本地验收通过（Batch 02 待发布）** | `list_products`: `{keyword?, status?, page?, size<=20}`；`get_product_detail`: `product_id XOR sku` | `agent-python/app/workers/tool_registry.py` → `catalog_router.py` → `P02Client.call_business_tool` | `POST /internal/v1/tools/products/list`、`/detail`（`InternalToolReceiptExecutor` + `BusinessReadOnlyToolService` + `ProductService` + V003 回执） | `products.read`；`merchant_id` 源自可信 Grant；Finish 锁定复核回执并渲染中文 | `llm`（Legacy）与 `unified`（共享 P02/V003） | **待 Batch 02 审批发布** | `BusinessReadOnlyToolsTests`、`test_v1_1_batch02_catalog_tools.py`、`V11Batch02CatalogToolsIT` |
| `list_orders` / `get_order_detail` | **1. 已实现且本地验收通过（Batch 02 待发布）** | `list_orders`: `{status?, start_time?, end_time?, time_zone?, page?, size<=20}`；`get_order_detail`: `order_id XOR order_no` | `agent-python/app/workers/tool_registry.py` → `catalog_router.py` → `P02Client.call_business_tool` | `POST /internal/v1/tools/orders/list`、`/detail`（`InternalToolReceiptExecutor` + `BusinessReadOnlyToolService` + `OrderService` + V003 回执） | `orders.read`；`merchant_id` 源自可信 Grant；明细上限 50 项、退款上限 20 项、零 PII | `llm`（Legacy）与 `unified`（共享 P02/V003） | **待 Batch 02 审批发布** | `BusinessReadOnlyToolsTests`、`test_v1_1_batch02_catalog_tools.py`、`V11Batch02CatalogToolsIT` |
| `get_inventory_summary` / `get_low_stock_products` | **4. 尚未实现（缺数据库字段）** | `product` 表当前无 `stock`/`inventory` 列 | 无 | 无 | 须先经独立 Schema 迁移（V005）审批 | 暂不开放 | **否** | 无 |

## 4. 生产反馈根因与现有问题

基于 OCI 生产 `shop_pilot_v1_release` 只读诊断（`conversation_id=8`）：

1. **简单问候耗时 12.521s（`execution_id=9`，`你好?`）**：
   - 走完 3 次串行 Qwen `qwen3.7-plus` 调用：INTERPRET（`3,007` prompt tokens）→ REVIEW（`3,022` prompt tokens）→ AGENT（`95` prompt tokens），合计 `6,124` 输入 Token；最终 `SSETransport` 与 Java `AgentResultEvidenceVerifier` 仍将其替换为固定问候语，3 次模型调用完全冗余（Java + Nginx 本身仅耗时约 `35 ms`）。
2. **商品查询失败并误报 `请求参数不合法`（`execution_id=10`，`我的店铺现在有什么商品?`，`5.773s`）**：
   - 平台尚未实现商品查询 Agent 工具；Semantic Router 在 Call 1 INTERPRET 后拒绝并统一抛出 `SEMANTIC_REJECTED`，经 `AgentStreamFailed` 映射为 `PARAM_INVALID`（`请求参数不合法`），既消耗了 1 次 `3,012` Token 的 LLM 调用，又向用户暴露了无关的技术性参数错误。
3. **缺少跨端分阶段耗时观测**：
   - 既往仅持久化了总 `duration_ms`，无法区分准入、Python 派发、语义识别、Provider 推理/首 Token、工具执行、知识检索与 Finish 提交耗时。

## 5. Batch 01 实现方案（本轮已完成本地代码与离线验证）

1. **零 Provider 简单对话快速路径（Task C）**：
   - 新增 Python [`fast_path.py`](../agent-python/app/semantics/fast_path.py) 与 Java [`SimpleDialogFastPath.java`](../backend-java/src/main/java/com/shoppilot/backend/service/SimpleDialogFastPath.java) 双端封闭白名单，覆盖 `GREETING` / `CAPABILITY` / `THANKS` 三类纯独立对话。
   - 严格排除任何含业务词、时间词、数字或 `知识库：` 前缀的混合输入（如“你好，帮我查一下今天销售额”必走正常业务链路）。
   - Python 在 `AgentWorker.run()`（`app/main.py` 中 `J01_FAST_PATH_ENABLED` 默认 `"false"`，保证 Java/Python 混部零协议冲突；双端升级后显式设为 `"true"` 启用）零模型调用返回 `fast_path` 标记；Java `EventValidator`、`RealExecutionResultReader` 与 `AgentResultEvidenceVerifier` 独立复核数据库权威 `USER` 消息与封闭回复文案，并由共享测试向量 `docs/contracts/v1_1_fast_path_vectors.json` 在双端联合校验一致性，保持完整认证、租户隔离、Execution 生命周期、Finish 与 SSE 持久化，不虚构模型或工具记录。
2. **商品查询友好能力限制与错误分类细化（Task B & E）**：
   - 在 `ErrorCode.java`、`sse_encoder.py` 与 `docs/API.md` 第 11 节新增 `CAPABILITY_UNSUPPORTED`（同步 JSON 对应 HTTP 422；已建 HTTP 200 SSE 流内通过 `event: error` + `done(FAILED)` 表达）与 `MISSING_BUSINESS_PARAM`（同步 JSON 对应 HTTP 400；已建 SSE 流内通过 `event: error` 表达）。
   - 对商品列表/详情、库存、订单明细、利润/退款等明确未开放能力返回封闭白名单中文说明（如“当前智能助手暂不支持直接查询商品列表，你可以前往商品管理页面查看。”），`agent_execution.status` 保持 `FAILED`（绝不误标成功），且在 `FinishExecutionCommand` / `EventValidator` / `RealExecutionResultReader` / `ChatSseWriter` 全链路白名单防注入。
   - 前端 `useChatExecutions.ts`、`useAssistant.ts`、`ExecutionDetails.vue`、`AssistantView.vue` 区分能力限制提示、补充参数提示与技术故障，并展示稳定的 `error_code`、`execution_id` 与快速响应 `0（快速响应）` Token 状态。
3. **跨端分阶段性能观测（Task D）**：
   - Python 与 Java 均输出按 `execution_id` / `request_id` 关联的单行脱敏 `agent_phase_timing` INFO 日志，明确区分未执行阶段（标记 `unexecuted`，不虚构 0ms），不记录 Prompt/密钥/高基数 Prometheus Label。

## 6. Batch 02 只读业务工具扩展计划（可执行设计）

### 6.1 数据库真实字段核查结论（基于 `database/migrations/V001__initial_schema.sql`）

- **`product` 表（真实存在）**：`id`, `merchant_id`, `sku`, `name`, `price` (`DECIMAL(12,2)` CNY), `status` (`ON_SALE` / `OFF_SHELF`), `created_at`, `updated_at`。
  - **字段缺口**：**不存在** `stock`、`inventory`、`low_stock_threshold`、`cost_price`、`category` 等字段。
- **`orders` 表（真实存在）**：`id`, `merchant_id`, `order_no`, `status` (`CREATED` / `PAID` / `COMPLETED` / `CANCELLED`), `order_amount`, `paid_amount`, `ordered_at`, `paid_at`, `completed_at`, `cancelled_at`, `created_at`, `updated_at`。
- **`order_item` 表（真实存在）**：`id`, `merchant_id`, `order_id`, `line_no`, `product_id`, `product_name`, `unit_price`, `quantity`, `line_amount`。
- **`refund` 表（真实存在）**：`id`, `merchant_id`, `order_id`, `refund_no`, `status` (`PROCESSING` / `SUCCEEDED` / `FAILED`), `amount`, `reason`, `failure_reason`, `requested_at`, `succeeded_at`。

> **硬性架构裁决**：由于当前数据库无库存与成本字段，**Batch 02 仅实施基于现有真实表的 4 个只读工具（商品 2 个 + 订单 2 个）**；库存类工具（`get_inventory_summary`、`get_low_stock_products`）与利润/成本工具严禁虚构字段，须留待后续批准 V005 数据库迁移后再启动。

### 6.2 统一安全复用架构（严禁为每个工具重复造轮子）

所有新增只读工具必须统一复用现有链路：
1. **统一权限与 Grant**：在 P01 `allowed_actions` 中沿用点分动作命名规范，新增 `products.read`、`orders.read`（均从可信 `ExecutionIdentity.merchantId()` 派生，严格绑定单次 `X-Execution-Grant`）。
2. **统一内部执行入口（P02 工具家族）**：在 Java 侧复用 `InternalToolController` + 共享的 `InternalToolExecutor` 模板（抽离自 `SalesSummaryToolService` 的锁检查、Grant 校验、V003 `agent_tool_receipt` 幂等认领/落盘与 `merchant_id` 隔离逻辑），分别暴露：
   - `POST /internal/v1/tools/products/list`（底层复用 `ProductService.list(merchantId, query)`）
   - `POST /internal/v1/tools/products/detail`（底层复用 `ProductService.detail(merchantId, productId)`）
   - `POST /internal/v1/tools/orders/list`（底层复用 `OrderService.list(merchantId, query)`）
   - `POST /internal/v1/tools/orders/detail`（底层复用 `OrderService.detail(merchantId, orderId)`）
3. **统一回执与 Finish 复核**：复用 V003 `agent_tool_receipt`（无需新表，按 `tool_name` 分发参数/结果投影校验），扩展 `AgentResultEvidenceVerifier`、`RealExecutionResultReader` 与 `FinishExecutionCommand.TOOLS` 支持多工具声明式校验与 Java 确定性结果渲染。
4. **统一 Python 工具注册表**：新增 `agent-python/app/workers/tool_registry.py`，统一管理各工具的 JSON Schema、参数严格校验、`P02Client` 分发方法、确定性中文结果渲染及空数据友好文案。

### 6.3 候选工具详细规格

| 工具名称 | 业务职责与典型问法 | 输入参数（`additionalProperties: false`） | 输出结构与空数据处理 | 分页/排序/筛选 | 权限与错误映射 |
| --- | --- | --- | --- | --- | --- |
| `list_products` | 查询当前商家商品列表。例：“我的店铺现在有什么商品？”、“看看在售商品”、“搜一下咖啡相关商品” | `status?: "ON_SALE"\|"OFF_SHELF"`, `keyword?: string(<=64)`, `page?: int(1..100, default 1)`, `page_size?: int(1..20, default 10)` | `{items:[{id,sku,name,price,currency:"CNY",status}], page, page_size, total, has_data}`；`total==0` 时返回 `SUCCEEDED` + “你的店铺目前还没有商品。”（或符合筛选条件的商品为空） | 默认按 `id DESC`；单页上限 `20` 防上下文溢出 | `products.read` + `merchant_id` 隔离；非法筛选返回 `PARAM_INVALID` |
| `get_product_detail` | 查询单个商品详情。例：“查一下 SKU-001 的价格和状态”、“商品 ID 12 详情” | 二选一互斥：`product_id?: PositiveId` 或 `sku?: string(1..64)` | `{found: true, product:{id,sku,name,price,currency:"CNY",status,created_at,updated_at}}`；未找到返回 `found:false` + “未找到对应商品，请确认商品编号或 SKU。”（不泄露跨租户存在性） | 单条精确查 | `products.read` + `merchant_id` 强制等值条件 |
| `list_orders` | 查询当前商家订单列表。例：“查一下最近的订单”、“昨天有哪些已支付订单？” | `status?: "CREATED"\|"PAID"\|"COMPLETED"\|"CANCELLED"`, `start_time?: UtcTime`, `end_time?: UtcTime`, `time_zone?: "Asia/Shanghai"`, `page?: int(1..100, default 1)`, `page_size?: int(1..20, default 10)` | `{items:[{id,order_no,status,order_amount,paid_amount,currency:"CNY",ordered_at,paid_at}], page, page_size, total, has_data}`；`total==0` 返回 `SUCCEEDED` + “当前条件下没有查询到订单记录。” | 默认按 `ordered_at DESC, id DESC`；单页上限 `20` | `orders.read` + `merchant_id` 隔离；金额统一字符串 `DECIMAL(12,2)` |
| `get_order_detail` | 查询单个订单明细与退款记录。例：“订单 ORD-20261212-001 详情”、“查一下订单 88 买了什么” | 二选一互斥：`order_id?: PositiveId` 或 `order_no?: string(1..64)` | `{found:true, order:{...}, items:[{line_no,product_id,product_name,unit_price,quantity,line_amount}], refunds:[{refund_no,status,amount,requested_at,succeeded_at}]}`；未找到返回 `found:false` + 友好提示 | 单条查，复用 `OrderService.detail` | `orders.read` + `merchant_id` 隔离，绝不跨租户泄露 |
| `get_inventory_summary` / `get_low_stock_products` | **暂缓（需 V005 Schema 迁移）** | 待 V005 新增 `product.stock_quantity`、`product.low_stock_threshold` 审批后定义 | 待定（严禁虚构库存数据） | 待定 | 须先完成 V005 迁移审批 |

### 6.4 Batch 02 实施任务拆解（供 Codex 接管按序推进）

1. **B2-1（Java 工具执行基座抽象）**：从 `SalesSummaryToolService` 抽离通用 V003 回执认领/落盘与 Grant 校验模板，新增 `ProductToolService`、`OrderToolService` 与对应 `/internal/v1/tools/products/*`、`/internal/v1/tools/orders/*` 端点；保持 `get_sales_summary` 原接口与行为 100% 兼容。
2. **B2-2（Java Evidence / Finish / SSE 多工具扩展）**：在 `AgentEvent`、`RealExecutionResultReader`、`AgentResultEvidenceVerifier`、`FinishExecutionCommand` 中按 `tool_name` 分发多工具参数校验、V003 回执一致性核验与确定性中文答案渲染（含空数据正常 `SUCCEEDED` 渲染）。
3. **B2-3（Python `ToolRegistry` 与 `P02Client` 扩展）**：建立 `agent-python/app/workers/tool_registry.py`，注册 `get_sales_summary` + 4 个只读工具，更新 `P02Client`、`AgentWorker` 及 `fast_path.py`（移除商品/订单列表的 `CAPABILITY_UNSUPPORTED` 提前拦截，仅保留库存与利润/成本的明确拦截）。
4. **B2-4（语义路由接入）**：先在离线确定性替身与 Legacy/Unified 路由测试中覆盖商品与订单自然语言问法，确保多工具选择与参数接地零幻觉。
5. **B2-5（测试矩阵）**：覆盖 4 个工具的正常/空数据/分页边界/非法参数/跨租户隔离/V003 回执伪造拒绝/Finish 原子回滚，零真实 Provider 消耗完成离线全量验收后再单独审批灰度上线。

## 7. 后续 Stage 3 集成与生产兼容策略

- **向后兼容**：V1.1 Batch 01 保持所有既有公开 API、SSE 事件帧结构与 Legacy/Typed v3/RAG/P05/Finish 契约兼容；新增 `fast_path` 字段仅在快速路径命中时出现在内部 SSE `done.execution_result`，旧测试与既有路径零破坏。
- **Stage 3 集成边界**：`Typed v3` 继续保留在 `SEMANTIC_PLAN_MODE=typed` 开关后，不与 Batch 01/02 混入生产默认路径；后续 Stage 3 恢复真实验收时，可直接复用 `ToolRegistry` 与分阶段耗时日志。
- **验收标准**：
  - Batch 01：本地确定性测试 100% 通过、真实 Provider 消耗 = 0、简单问候 0 次模型调用、商品查询返回 `CAPABILITY_UNSUPPORTED` 友好说明且不误标 `SUCCEEDED`、生产环境零变更。
  - Batch 02：4 个只读工具复用 P02/V003/Finish 安全基座，空数据返回正常业务说明，双租户隔离与回归 100% 通过后方可单独申请生产发布窗口。
