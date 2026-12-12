# ShopPilot AI V1.1 — Batch 02 工程交接与最终验收文档

更新时间：`2026-12-12 (Asia/Shanghai)`  
当前状态：**`V1_1_BATCH01 = CLOSED`** · **`V1_1_BATCH02_ENGINEERING = CLOSED`** · **`V1_1_REAL_MODEL_ACCEPTANCE = PENDING`** · **`PUBLIC_RELEASE = LIVE`** · **`PRODUCTION_CHANGED = FALSE`**

---

## 1. Git 基线与提交边界

- **本地仓库**：`D:\Project\shop-pilot-ai`
- **当前分支**：`main`
- **Batch 01 原子提交（已完成，未 Push）**：`2c1a0fc2c577eec31bfceae40f4ae0a1125d07ee`（`feat(agent): add deterministic fast path and user-friendly execution errors`）
- **Batch 02 原子提交（本地提交，未 Push）**：`feat(agent): add product and order read-only business tools`
- **生产环境**：OCI Osaka ARM64 原生六服务继续运行 V1（`5fbc533455b1e5b6ae5544ac0415839fd99ef9f9`），**零变更**；历史 SQLite 实验账本（`runtime-data/*.sqlite3` 全部 7 份）SHA-256 **零变更**；本轮真实 Qwen / Embedding / Rerank 调用数 = **0**。

---

## 2. Batch 02 最终代码审查发现与闭环修复

在 Batch 02 最终工程验收中定位并彻底修复了以下 3 项关键问题：

1. **混部兼容性硬门禁（`execution.agent.catalog-tools.enabled` 默认关闭）**：
   - 风险：旧版 V1 Python（`5fbc5334`）的 `P01Context.validate_authorized_context()` 仅允许 4 动作或 5 动作（+`knowledge.candidates.validate`）；若新版 Java 默认直接签发 `products.read`/`orders.read`，在“先 Java 后 Python”的滚动窗口内会导致旧 Python 拒绝全部对话。
   - 修复：在 `application.properties` 与 `ExecutionGrantService.java` 中新增 `execution.agent.catalog-tools.enabled=false`（默认关闭），恢复 `ExecutionGrantService.ACTIONS` 为 V1 四动作集合，新增 `CATALOG_ACTIONS`；仅当开关显式开启时才签发与放行 `products.read`/`orders.read`，关闭时 `verifyContext()` 自动过滤回 V1 动作集并拒绝新工具 `verifyTool()`。新增 `ExecutionGrantServiceTests#catalogScopeIsOnlyIssuedAndVerifiedWhenEnabledForMixedVersionCompatibility` 专项验证。
2. **分页越界空页与边界提示精确化（Java/Python 双端一致）**：
   - 风险：原 `BusinessToolAnswerRenderer.java` 与 `tool_registry.py` 将 `has_data=true && items=[]`（如 `total=5, page=2`）与空店铺（`total=0`）混为一谈，误报「你的店铺目前还没有商品/订单记录」。
   - 修复：双端严格拆分为三分支——空结果（`!has_data || total==0`）、越界空页（`共查询到 {total} 个商品/笔订单，第 {page} 页没有更多数据，请查看更早的页码。`）、正常分页（明确展示 `第 {page} 页，当前展示第 {start}-{end} 个/笔`，并区分「还有更多，可继续查看第 N+1 页」「当前已是最后一页」「已展示全部结果」）。双端单测均已覆盖。
3. **回执结构前置强校验（`AgentResultEvidenceVerifier.verify()`）**：
   - 风险：此前新业务工具的 `resultJson` 结构完整性仅在 `FinishExecutionCommand.validate()` 中检验，未在 `AgentResultEvidenceVerifier.matchReceipts()` 中前置拦截。
   - 修复：在 `FinishExecutionCommand` 暴露 `validateCatalogToolReceipt(...)` 并加强 `page`/`size`/`items_total`/`items_truncated` 类型校验，`AgentResultEvidenceVerifier.matchReceipts()` 即刻调用并在异常时抛出 `EvidenceRejected(EVIDENCE_MISMATCH)`。新增负向单测覆盖。

---

## 3. Batch 02 六项工具能力矩阵

| # | 工具名称 | 状态 | 权限动作 | Java P02 / 核验入口 | 核心边界 |
| --- | --- | --- | --- | --- | --- |
| 1 | `get_sales_summary` | 已实现（V1 生产可用） | `sales.read` | `POST /internal/v1/tools/sales-summary` | V003 回执 + Finish 复核；已重构复用 `InternalToolReceiptExecutor` |
| 2 | `search_store_knowledge` | 已实现（V1 生产可用，前缀模式） | `knowledge.candidates.validate` | Qdrant `merchant_id` 过滤 + P05 + Finish HMAC | 显式 `知识库：` 前缀在 Legacy 可达；含「商品」词的知识库提问不被目录路由劫持 |
| 3 | `list_products` | **Batch 02 新增（默认受开关保护）** | `products.read` | `POST /internal/v1/tools/products/list` | `keyword`/`status`/`page`/`size<=20`，SQL 参数绑定防注入，空列表正常 `SUCCEEDED` |
| 4 | `get_product_detail` | **Batch 02 新增（默认受开关保护）** | `products.read` | `POST /internal/v1/tools/products/detail` | `product_id XOR sku`，强制商家隔离，不泄露跨商家存在性，无虚构库存/成本 |
| 5 | `list_orders` | **Batch 02 新增（默认受开关保护）** | `orders.read` | `POST /internal/v1/tools/orders/list` | `status`/`start_time`/`end_time`/`page`/`size<=20`，Asia/Shanghai 自然日，零 PII |
| 6 | `get_order_detail` | **Batch 02 新增（默认受开关保护）** | `orders.read` | `POST /internal/v1/tools/orders/detail` | `order_id XOR order_no`，明细上限 50 项（`items_truncated`），退款上限 20 项，零 PII |

> **显式非实现范围**：库存查询、利润/成本分析、商品/订单写操作与 V005 数据库迁移均未实施，继续在 `fast_path.py` / `SimpleDialogFastPath.java` 中返回 `CAPABILITY_UNSUPPORTED`。

---

## 4. 全量验证与真实组件隔离回归结果（真实 Provider = 0）

| 套件 | 执行范围与环境 | 结果 |
| --- | --- | --- |
| **Java 全量单元测试** | `mvn -o "-DargLine=-Djdk.httpclient.disableRetryConnect=true" test` | **2,490 passed, 0 failed, 0 errors, 0 skipped**（01:09 min） |
| **Python 全量测试** | `pytest -q`（隔离清理宿主 `KNOWLEDGE_RERANK_API_KEY`） | **5,100 passed, 0 failed, 0 skipped**（88.91s） |
| **Frontend 单测 + 类型检查 + 构建** | `npm run test:unit` + `npm run type-check` + `npm run build` | **12/12 passed**，`vue-tsc` PASS，`vite build` PASS（5.08s） |
| **Batch 02 真实组件隔离联验** | `V11Batch02CatalogToolsIT`（Real Spring Boot + Real Python + 隔离 MySQL 8.0.46 `shop_pilot_auth_test` + 隔离 Redis DB 15 + Fake Provider） | **1/1 PASS**（9.794s，3 合成商家 20 场景，MySQL/Redis 零残留） |
| **最小真实组件 RAG 共存回归** | `KnowledgeIngestionHttpIT#v11Batch02CatalogToolsAndFastPathCoexistWithRag`（Real Java + Real Python + 隔离 MySQL + 隔离 Redis DB 15 + 开发虚拟机既有隔离 Qdrant 1.20.2 经临时 SSH 转发 + Fake Provider/Embedding，同时开启 `catalog-tools.enabled=true`、`J01_FAST_PATH_ENABLED=true`、`knowledge.retrieval/answer.enabled=true`） | **1/1 PASS**（14.72s，全部 6 项 RAG 共存/跨租户/P05/Finish HMAC 篡改/SSE 持久化断言通过；15 表计数归 0、Redis DB 15 归 0、临时 Qdrant 集合删除确认、临时 SSH 隧道已关闭） |

---

## 5. 下一步门禁与关联文档

1. **真实 Qwen 验收待授权**：详细 6 场景（A1–A6）与精确预算核算（**24 次 Qwen Chat** = 6 场景 × 4 阶段，Embedding = 0，Rerank = 0，关闭自动重试）见 [V1.1 增量发布与回滚预案](V1_1_INCREMENTAL_RELEASE_RUNBOOK.md#7-真实-qwen-qwen37-plus-自然语言工具选择验收预案待独立预算授权)。
2. **V1.1 第一批增量发布顺序与回滚预案**：详见 [V1.1 增量发布与回滚预案](V1_1_INCREMENTAL_RELEASE_RUNBOOK.md)。
3. **未授权禁止事项**：在真实 Qwen 验收通过并获负责人显式批准前，禁止 `git push`、禁止变更 OCI Osaka 生产环境、禁止启动 Batch 03。
