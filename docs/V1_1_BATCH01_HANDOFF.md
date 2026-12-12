# ShopPilot AI V1.1 — Batch 01 工程交接文档（供 Codex 接管）

生成时间：`2026-12-12 (Asia/Shanghai)`  
当前阶段结论：**`V1_1_BATCH01 = READY_FOR_REVIEW`** · **`PUBLIC_RELEASE = LIVE`** · **`PRODUCTION_CHANGED = FALSE`**

---

## 1. Git 基线与生产隔离状态

- **本地仓库**：`D:\Project\shop-pilot-ai`
- **当前分支**：`main`
- **基准 HEAD**：`5fbc533455b1e5b6ae5544ac0415839fd99ef9f9`（与远端 `origin/main` 和 OCI `/opt/shoppilot` 一致）
- **暂存区**：空（本轮未执行 `git add`、`git commit`、`git push`、`git reset`、`git clean`）
- **生产环境**：OCI Osaka ARM64 原生六服务继续运行 V1（`5fbc533455b1e5b6ae5544ac0415839fd99ef9f9`），**未修改任何生产代码、配置、数据库、Redis、Qdrant、Nginx、UFW 或 Docker 回滚资产**；历史实验账本（`runtime-data/*.sqlite3`）零变更；本轮真实 Provider（Qwen/Embedding/Rerank）请求数为 **0**。

## 2. 本轮新增与修改文件清单

### Python (`agent-python/`)
| 文件 | 变更类型 | 核心职责 |
| --- | --- | --- |
| `agent-python/app/semantics/fast_path.py` | **新增** | 简单对话快速路径匹配器（`GREETING` / `CAPABILITY` / `THANKS`）及未开放能力分类器（商品/订单明细/库存/利润退款），提供与 Java 严格一致的封闭中文文案白名单。 |
| `agent-python/app/workers/agent_worker.py` | 修改 | 引入 `fast_path_enabled`（默认 `False`，`main.py` 亦默认 `"false"` 以保障 Java/Python 混部兼容，双端升级后显式开启）与 `WorkerTimings`；实现零 Provider 快速路径与明确未开放能力快速拦截；在 `_semantic_decision()` 中区分 `UNSUPPORTED` / `CLARIFICATION_REQUIRED` / `SEMANTIC_CONFLICT` 到 `CAPABILITY_UNSUPPORTED` / `MISSING_BUSINESS_PARAM`；采集各阶段真实耗时。 |
| `agent-python/app/execution/execution_orchestrator.py` | 修改 | 采集 `p01_context_ms`，透传 `user_error_code` / `user_message` / `timings` 到 `AgentStreamFailed` 与 `ComputedExecution`。 |
| `agent-python/app/transport/sse_encoder.py` | 修改 | 新增 `CAPABILITY_UNSUPPORTED`、`MISSING_BUSINESS_PARAM` 错误码；在 `RealDoneResult` 支持可选 `fast_path` 字段，严格约束其仅允许在 `SUCCEEDED` + 0 模型调用 + 0 工具调用 + 无 `knowledge` 时出现。 |
| `agent-python/app/transport/sse_transport.py` | 修改 | 输出快速路径 `DeltaEvent` 与 `fast_path` 标记；在失败时透传白名单 `user_message`；输出按 `execution_id`/`request_id` 关联的单行脱敏 `agent_phase_timing` INFO 日志（未执行阶段标 `unexecuted`）。 |
| `agent-python/app/main.py` | 修改 | 读取 `J01_FAST_PATH_ENABLED`（默认 `"false"`，严格校验 `"true"\|"false"`，避免未升级 Java 收到未知 `fast_path` 字段）并传入 `AgentWorker`。 |
| `agent-python/tests/test_v1_1_fast_path_and_errors.py` | **新增** | 覆盖简单问候/能力介绍/感谢、混合业务防误拦截、商品/库存/订单/利润能力限制、J01 端到端 SSE 帧、伪造 `fast_path` 拒绝与 `agent_phase_timing` 日志脱敏断言。 |

### Java (`backend-java/`)
| 文件 | 变更类型 | 核心职责 |
| --- | --- | --- |
| `backend-java/src/main/java/com/shoppilot/backend/service/SimpleDialogFastPath.java` | **新增** | Java 侧独立快速路径匹配器与错误文案封闭白名单（与 Python `fast_path.py` 一一对应），杜绝未核验自由文本穿透。 |
| `backend-java/src/main/java/com/shoppilot/backend/common/exception/ErrorCode.java` | 修改 | 新增 `CAPABILITY_UNSUPPORTED`（422）与 `MISSING_BUSINESS_PARAM`（400）。 |
| `backend-java/src/main/java/com/shoppilot/backend/agent/sse/AgentEvent.java` | 修改 | `RealExecutionResult` 增加可选 `fastPath` 字段并保留全部旧重载构造器。 |
| `backend-java/src/main/java/com/shoppilot/backend/agent/sse/EventValidator.java` | 修改 | 放行内部 SSE `execution_result.fast_path`（与 `knowledge` 互斥）；错误事件文案经 `SimpleDialogFastPath.safeErrorMessage` 白名单过滤。 |
| `backend-java/src/main/java/com/shoppilot/backend/agent/sse/RealExecutionResultReader.java` | 修改 | 对合法 `fast_path` 放行 0 模型调用 `SUCCEEDED`（继续对非 `fast_path` 强制 3 阶段语义模型历史）；错误文案经白名单过滤。 |
| `backend-java/src/main/java/com/shoppilot/backend/service/AgentResultEvidenceVerifier.java` | 修改 | 可选注入 `ChatMessageMapper`，对 `fast_path` 在 `verify()` 与 `prepareFinish()` 双阶段基于数据库权威 `USER` 消息独立复核；防伪造拦截；保留白名单能力限制文案。 |
| `backend-java/src/main/java/com/shoppilot/backend/dto/FinishExecutionCommand.java` | 修改 | 失败收敛时通过 `SimpleDialogFastPath.safeErrorMessage` 保留封闭能力限制说明，同时拒绝任何非白名单上游错误文本。 |
| `backend-java/src/main/java/com/shoppilot/backend/service/AgentHttpDelivery.java` | 修改 | `Terminal` 增加可选 `errorMessage`（兼容旧构造器），增加 `markFirstSseEvent()` 单调时钟打点。 |
| `backend-java/src/main/java/com/shoppilot/backend/service/AgentExecutionCoordinator.java` | 修改 | 记录 `admissionMs`、`workerDispatchMs`、`finishMs` 单调耗时。 |
| `backend-java/src/main/java/com/shoppilot/backend/service/AgentExecutionRuntime.java` | 修改 | 采集准入耗时并输出 `execution_id` 关联的单行 `agent_phase_timing` INFO 日志；透传安全 `errorMessage` 至 `Terminal`。 |
| `backend-java/src/main/java/com/shoppilot/backend/controller/ChatSseWriter.java` | 修改 | 公开 SSE `error` 事件使用 `SimpleDialogFastPath.safeErrorMessage(code, result.errorMessage())`。 |
| `backend-java/src/main/java/com/shoppilot/backend/controller/ChatStreamController.java` | 修改 | 在发送首个公开 `accepted` SSE 事件后记录 `delivery.markFirstSseEvent()`。 |
| `backend-java/src/test/java/com/shoppilot/backend/service/V11FastPathAndErrorContractTests.java` | **新增** | 覆盖 Java 独立匹配、错误白名单防注入、伪造 `fast_path` 协议及证据拒绝、能力介绍持久化与商品能力限制保留。 |

### Frontend (`frontend/`) 与文档 (`docs/`)
| 文件 | 变更类型 | 核心职责 |
| --- | --- | --- |
| `frontend/src/composables/useChatExecutions.ts` | 修改 | 在 `ChatExecution` 上记录 `streamErrorCode`。 |
| `frontend/src/composables/useAssistant.ts` | 修改 | 在 `LocalTurn` 上记录 `errorCode`（兼容 SSE error 与 ApiError）。 |
| `frontend/src/views/assistant/ExecutionDetails.vue` | 修改 | 区分“当前能力暂不支持”/“需补充查询条件”与技术失败标签；展示稳定 `错误码` 与 `执行 ID`；快速响应成功时 Token 展示为 `0（快速响应）`。 |
| `frontend/src/views/assistant/AssistantView.vue` | 修改 | 能力限制/缺参使用友好提示样式（`chat-alert--notice`）；技术故障附带脱敏 `errorCode · #executionId`。 |
| `frontend/src/styles/assistant.css` | 修改 | 补充 `NOTICE` 徽章与 `.chat-alert--notice` 柔和提示样式。 |
| `frontend/tests/unit/assistant-errors.test.ts` | **新增** | 验证 `CAPABILITY_UNSUPPORTED` 不会误标 `SUCCEEDED` 且正确记录错误码，以及快速响应零 Token 终态记录。 |
| `frontend/package.json` | 修改 | 将 `tests/unit/assistant-errors.test.ts` 加入 `npm run test:unit`。 |
| `docs/API.md` | 修改 | 第 11 节错误码表同步补充 `MISSING_BUSINESS_PARAM`（400）与 `CAPABILITY_UNSUPPORTED`（422），确保与 Python/Java 错误码测试一致。 |
| `docs/contracts/v1_1_fast_path_vectors.json` | **新增** | Java 与 Python 共享的 45 条简单对话快速路径测试向量与标准回复契约。 |
| `docs/V1_1_AGENT_EXPANSION_PLAN.md` | **新增** | V1.1 完整规划、能力矩阵、Batch 02 只读工具详细设计与可执行任务拆解。 |
| `docs/V1_1_BATCH01_HANDOFF.md` | **新增** | 本交接文档。 |

## 3. 测试与本地性能证据（真实 Provider 请求 = 0）

- **Python 全量普通测试**：`5093 passed, 0 failed, 0 skipped`（80.42s），含新增 `test_v1_1_fast_path_and_errors.py`（含 45 条跨语言共享向量与 `J01_FAST_PATH_ENABLED=false` 混部安全测试）及全部既有语义、知识库、SSE、Typed v3 回归。
- **Java 全量普通测试**（`mvn -o "-DargLine=-Djdk.httpclient.disableRetryConnect=true" test`）：`2483 passed, 0 failed, 0 errors, 0 skipped`（59.84s），含新增 `V11FastPathAndErrorContractTests`（含 45 条跨语言共享向量与旧版 Python 兼容性测试）。
- **Frontend**：`npm run test:unit` **11/11 passed**，`npm run type-check`（`vue-tsc --noEmit`）PASS，`npm run build`（Vite）PASS（5.57s）。
- **本地隔离环境快速路径实测（Mock P01，0 次 Provider 调用）**：
  - `你好？`：0 次模型调用，Python 侧总耗时约数毫秒（对比 V1 生产 3 次模型调用 `12,521 ms`），`provider_total_ms=unexecuted`。
  - `我的店铺现在有什么商品？`：0 次模型调用，Python 侧总耗时约数毫秒（对比 V1 生产 1 次模型调用失败 `5,773 ms`），返回 `CAPABILITY_UNSUPPORTED` 与友好中文提示。
  - 注：上述耗时为本地隔离环境实测值，**不宣称为公网生产性能**（公网性能须在 Batch 01 获批发布后实测）。

## 4. 已知风险与未完成事项

1. **尚未部署至 OCI 生产**：本轮仅完成本地开发与离线测试，OCI 生产仍运行 V1 `5fbc5334`；需经负责人 Review、Git 提交并走发布审批窗口后再增量构建部署。
2. **Batch 02 尚未开始**：商品与订单只读 Agent 工具（`list_products`、`get_product_detail`、`list_orders`、`get_order_detail`）仅完成详细设计，尚未写业务代码。
3. **库存字段缺失**：`product` 表无库存列，`get_inventory_summary` / `get_low_stock_products` 须等待独立 V005 数据库迁移审批。
4. **Java 全量单元测试**：本轮已运行全部受影响的 11 个核心测试类（324 用例全绿）；提交前建议由 Codex 或负责人顺手执行一次全量 `mvn -o test` 与全量 `pytest`。

## 5. Codex 接管后的下一步操作清单

1. **Review 并提交 Batch 01**：审阅本轮 31 个变更/新增文件（23 个已跟踪修改 + 8 个新增文件），执行全量本地离线回归（`pytest` + `mvn -o "-DargLine=-Djdk.httpclient.disableRetryConnect=true" test` + `npm run test:unit && npm run build`），确认无误后在负责人授权下原子提交。
2. **如获批灰度上线 Batch 01**：按原生增量部署策略（`git pull --ff-only` → Java `mvn package` → Frontend `npm run build` → `systemctl restart shoppilot-agent shoppilot-backend shoppilot-frontend`），验证 `/etc/shoppilot/shoppilot-release-v1.env` 未变更且 6 项服务健康。
3. **启动 Batch 02（按 `docs/V1_1_AGENT_EXPANSION_PLAN.md` 第 6 节）**：
   - 先抽象 Java P02 + V003 回执公共执行器，接入 `list_products`、`get_product_detail`、`list_orders`、`get_order_detail`；
   - 同步建立 Python `tool_registry.py` 并解除 `fast_path.py` 中对商品/订单列表的提前拦截（仅保留库存与利润/成本的能力限制拦截）。

## 6. 必须严格守住的历史契约（接管红线）

- **零信任 Java 复核不可绕过**：Python 输出的任何自由文本、工具参数或错误文案均视为不可信；无工具成功仅允许封闭白名单（`SimpleDialogFastPath`），错误文案仅允许封闭白名单或 `ErrorCode.getMessage()`。
- **能力不足不可伪装成功**：未开放能力必须保持 `agent_execution.status = FAILED` + `CAPABILITY_UNSUPPORTED`，不得记为 `SUCCEEDED`；业务空数据（如 0 笔订单、未来 0 个商品）则属于正常 `SUCCEEDED`，不得映射为失败。
- **API.md 错误码同步约束**：`agent-python/tests/test_sse_encoder.py::test_error_code_whitelist_matches_api_section_11` 强校验 `sse_encoder.ErrorCode` 与 `docs/API.md` 第 11 节完全一致，增删错误码须同步更新三处（`ErrorCode.java`、`sse_encoder.py`、`docs/API.md`）。
- **既有实验与生产边界不变**：严禁修改 `runtime-data/*.sqlite3` 历史账本；严禁在无授权下开启生产 `Typed v3`、多轮历史继承或 Reranker；`fast_path_enabled` 仅在 `app/main.py` 入口默认开启，保持既有 `AgentWorker` 单元测试构造行为兼容。
