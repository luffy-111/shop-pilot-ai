# ShopPilot AI V1.1 — 第一批功能增量发布与回滚预案（Batch 01 + Batch 02）

生成时间：`2026-12-12 (Asia/Shanghai)`  
适用目标：OCI Osaka ARM64 原生六服务（公网入口 `https://shop.wgqiang.com`）  
当前生产基线：`5fbc533455b1e5b6ae5544ac0415839fd99ef9f9`（V1 Limited Release）  
当前文档状态：**预案就绪，待真实 Qwen 验收通过并获负责人正式发布授权后执行；生产环境尚未变更。**

---

## 1. 增量发布范围（无数据库迁移）

本次 V1.1 第一批增量发布合并以下两批本地原子提交（均不引入 V005 数据库迁移，保持现有 MySQL V001–V004 表结构、Qdrant 集合与 Redis 命名空间不变）：

1. **Batch 01（`2c1a0fc2c577eec31bfceae40f4ae0a1125d07ee`）**：
   - 确定性零模型快速路径（独立问候、身份介绍、能力介绍、感谢），带跨语言 45 向量契约与 NFKC/零宽字符清洗；
   - 精细化执行错误码（`CAPABILITY_UNSUPPORTED`、`MISSING_BUSINESS_PARAM`）与安全中文提示白名单；
   - 后端执行阶段耗时日志（`agent_phase_timing`）与前端错误分级展示。
2. **Batch 02（本地原子提交 `feat(agent): add product and order read-only business tools`）**：
   - 公共 V003 只读工具执行器 `InternalToolReceiptExecutor`（`SalesSummaryToolService` 与 4 个新工具共享）；
   - 四个只读商品/订单业务工具：`list_products`、`get_product_detail`、`list_orders`、`get_order_detail`；
   - Java 特性开关 `execution.agent.catalog-tools.enabled`（**默认 `false`**，确保与旧版 Python 100% 混合版本兼容）；
   - Python 统一 6 工具 `ToolRegistry`、Legacy `catalog_router`（`INTERPRET → REVIEW`）及确定性中文渲染；
   - 前端单一能力真源 `assistantCapabilities.ts` 与工作台示例/工具名称展示更新。

> **保持关闭的能力**：`Typed v3`（`SEMANTIC_PLAN_MODE=legacy`）、多轮历史继承、Hybrid Retrieval、Reranker、库存查询、利润分析与所有写操作工具。

---

## 2. 发布前置门禁（未全部满足不得推进生产）

| # | 门禁项 | 当前状态 | 说明 |
| --- | --- | --- | --- |
| 1 | Batch 01 原子提交与工程验收 | **PASS** | `2c1a0fc2c577eec31bfceae40f4ae0a1125d07ee` |
| 2 | Batch 02 最终代码审查与三项问题修复 | **PASS** | 混部开关、分页越界文案、`verify()` 回执结构校验已闭环 |
| 3 | 全量离线/隔离测试与最小真实组件 RAG 回归 | **PASS** | Java 2,490 + Python 5,100 + Frontend 12/12 + `V11Batch02CatalogToolsIT` + `KnowledgeIngestionHttpIT#v11Batch02CatalogToolsAndFastPathCoexistWithRag` |
| 4 | **真实 Qwen `qwen3.7-plus` 自然语言工具选择验收（6 场景 A1–A6）** | **PENDING** | 须获负责人批准 **24 次真实 Qwen Chat 预算**（详见第 7 节）并完成隔离真实验收 |
| 5 | 负责人显式批准 `git push` 与生产发布窗口 | **PENDING** | 严禁未授权推送或修改生产服务器 |

---

## 3. 特性开关与混合版本兼容性矩阵

两个新特性开关均默认关闭，彻底消除升级窗口内的协议断裂风险：

| 服务 | 配置项 | 默认值 | 兼容行为 |
| --- | --- | --- | --- |
| `backend-java` | `execution.agent.catalog-tools.enabled` | `false` | 关闭时仅签发 V1 原有 4 动作（`context.read`, `sales.read`, `products.top.read`, `refunds.read`）或 + `knowledge.candidates.validate`，**与旧版 V1 Python `P01Context` 100% 兼容**；开启后签发 6/7 动作并开放 4 个新 P02 端点校验 |
| `agent-python` | `J01_FAST_PATH_ENABLED` | `false` | 关闭时不输出 `fast_path` 协议扩展字段，完全沿用 V1 路径；开启后启用独立简单对话零模型快速路径（Java 端同步校验权威 `USER` 消息） |

混合部署安全性：
- **新 Java（`catalog-tools.enabled=false`）+ 旧 V1 Python**：**安全兼容**（Grant 动作集合与 V1 完全一致，旧 Python 不发送 `fast_path`，全部 V1 销售/RAG 链路正常）。
- **新 Java（`catalog-tools.enabled=false`）+ 新 Python（`J01_FAST_PATH_ENABLED=false`）**：**安全兼容**（新 Python 识别 4/5/6/7 动作集合；未开启目录开关时仅执行 V1 能力）。
- **新 Java（`catalog-tools.enabled=true`）+ 旧 V1 Python**：**禁止**（旧 V1 Python `P01Context` 会拒绝 `products.read`/`orders.read`）。因此必须严格遵守第 4 节发布顺序！

---

## 4. 受控发布顺序（OCI Osaka ARM64 原生六服务）

> 生产操作前先完成：只读确认六服务健康、记录当前 `backend-java` JAR / `agent-python` 提交哈希 / `frontend` dist 校验和、备份 systemd drop-in / env 配置（不读取输出明文凭据）、确认 MySQL/Redis/Qdrant 无需任何结构或数据改动。

### Step 1：同步源码并构建产物（不重启生产服务）
1. 负责人批准推送后，OCI Osaka `/opt/shoppilot` 执行 `git fetch origin && git merge --ff-only origin/main`，核验 HEAD 与本地一致。
2. 保留当前运行中的 V1 产物快照路径（例如旧 JAR 与旧 `frontend/dist` 备份目录，便于秒级回滚）。
3. 在服务器原位构建新版制品：
   - Java：`mvn -DskipTests package`（校验新 JAR SHA-256）；
   - Python：校验虚拟环境依赖无新增第三方包（Batch 01/02 **零新增 Python/Java/Frontend 第三方依赖**）；
   - Frontend：`npm run build` 输出至候选静态目录。

### Step 2：部署新版 Java（新开关保持关闭）
1. 确认 Java 环境配置保持 `EXECUTION_AGENT_CATALOG_TOOLS_ENABLED=false`（或未设置即默认 `false`），同时保持 `SEMANTIC_PLAN_MODE=legacy`、`KNOWLEDGE_INDEX_ENABLED`/`KNOWLEDGE_RETRIEVAL_ENABLED`/`KNOWLEDGE_ANSWER_ENABLED` 沿用 V1 现网值。
2. 等待正在运行的 Agent 执行自然排空（短窗口内观察无活跃 `RUNNING` 执行）。
3. 切换 JAR 并重启 `shoppilot-backend-java.service`；验证 `/actuator/health` = `UP` 与登录/既有接口健康。

### Step 3：部署新版 Python（快速路径暂保持关闭）
1. 确认 Python 环境配置保持 `J01_FAST_PATH_ENABLED=false`、`SEMANTIC_PLAN_MODE=legacy`、`J01_SEMANTIC_MODE=llm`、`J01_WORKER_MODE=real`。
2. 重启 `shoppilot-agent-python.service`；验证 Python `/health` 与 Java→Python 内部连通性。

### Step 4：双端就绪后受控开启 V1.1 特性开关
1. 确认新版 Java 与新版 Python 均运行在目标 Commit 且健康。
2. 先在 Java 环境配置中启用 `execution.agent.catalog-tools.enabled=true` 并重启 `shoppilot-backend-java.service`（此时新版 Python 已支持 6/7 动作集合）。
3. 在 Python 环境配置中启用 `J01_FAST_PATH_ENABLED=true` 并重启 `shoppilot-agent-python.service`（此时新版 Java 已支持 `fast_path` 权威复核）。

### Step 5：切换 Frontend 静态构建产物
1. 原子替换 Nginx 指向的 `frontend/dist` 目录（保留 V1 `dist` 备份目录），执行 `nginx -t && systemctl reload nginx`。
2. 确认不改动 UFW、WireGuard、TLS 证书与东京跳板机代理配置。

---

## 5. 发布后点验清单（只读 / 最小验证）

1. **服务健康**：六个原生服务（MySQL、Redis、Qdrant、agent-python、backend-java、Nginx）全部 `active`；`/actuator/health` 与公网 `https://shop.wgqiang.com` 正常返回。
2. **双角色登录与权限隔离**：`MERCHANT_ADMIN`（`qiang`）与 `SYSTEM_ADMIN`（`shop-root`）登录与路由隔离无回归。
3. **快速路径点验**：在 `/assistant` 发送 `你好？`、`你能做什么？` → 亚秒级 `SUCCEEDED`，`prompt_tokens=null`（零 Qwen 调用），展示 6 项真实开放能力。
4. **商品/订单空态或实态点验**：发送 `我的店铺现在有什么商品？`、`我最近有哪些订单？` → 返回 `SUCCEEDED` 与自然中文结果（绝不返回 `PARAM_INVALID`），V003 `agent_tool_receipt` 落库准确。
5. **既有能力回归**：发送一条销售额查询与一条 `知识库：` 问答 → 原有 P02/P05/Finish/SSE 来源核验完全正常。
6. **未开放能力拦截**：发送 `看看库存不足的商品` → 返回 `FAILED` + `CAPABILITY_UNSUPPORTED` + 友好中文说明，前端以柔和引导态展示。

---

## 6. 秒级降级与完整回滚步骤

### 场景 A：仅需立即关闭新功能（秒级特性降级，无需回退代码）
1. 将 Python `J01_FAST_PATH_ENABLED` 设为 `false` 并重启 `shoppilot-agent-python.service`。
2. 将 Java `execution.agent.catalog-tools.enabled` 设为 `false` 并重启 `shoppilot-backend-java.service`。
3. 生效结果：所有新 Grant 立即退回 V1 4/5 动作范围，新目录工具端点被 `ExecutionGrantService` 拒绝，快速路径关闭，零数据影响。

### 场景 B：完整代码与制品回滚至 V1（`5fbc533455b1e5b6ae5544ac0415839fd99ef9f9`）
> 注意回滚顺序与升级相反：**先降级/回滚 Python 与关闭开关，再回滚 Java，最后回滚 Frontend**！
1. 恢复 Nginx 指向备份的 V1 `frontend/dist` 并 `nginx -t && systemctl reload nginx`。
2. 先在 Java/Python 环境配置中移除或关闭 `execution.agent.catalog-tools.enabled` 与 `J01_FAST_PATH_ENABLED`。
3. 切回 V1 Python 代码基线（`5fbc533455b1e5b6ae5544ac0415839fd99ef9f9`）并重启 `shoppilot-agent-python.service`。
4. 切回备份的 V1 `backend-java` JAR 并重启 `shoppilot-backend-java.service`。
5. 验证六服务健康、登录、销售查询与 `知识库：` 问答恢复 V1 状态。因本次增量零数据库迁移，无需任何数据库回滚或停写回迁。

---

## 7. 真实 Qwen `qwen3.7-plus` 自然语言工具选择验收预案（待独立预算授权）

> **当前状态：`V1_1_REAL_MODEL_ACCEPTANCE = PENDING`（本轮真实 Qwen/Embedding/Rerank 调用数严格为 `0`）。**  
> 本验收须在隔离环境（Real Java + Real Python + 隔离 MySQL `shop_pilot_auth_test` + 隔离 Redis DB 15，不触碰 OCI 生产库/Redis）下执行，且**必须关闭所有自动重试（`retries=0`）**。

### 7.1 六条核心验收请求（A1–A6）与合成测试夹具

| 编号 | 测试商家夹具 | 自然语言输入 | 预期工具 | 预期规范参数 / 断言要点 | 预期状态与结果 |
| --- | --- | --- | --- | --- | --- |
| **A1** | 商家 A（2 个商品：红富士苹果 ON_SALE、龙井绿茶 OFF_SHELF） | `我的店铺现在有什么商品？` | `list_products` | `{"page":1,"size":10}`；V003 回执 `SUCCEEDED`；包含商家 A 商品、不含商家 B 商品 | `SUCCEEDED`，自然中文列表，分页尾注准确 |
| **A2** | 商家 A（同上） | `帮我找一下名称包含苹果的在售商品` | `list_products` | `{"keyword":"苹果","status":"ON_SALE","page":1,"size":10}`；命中红富士苹果、排除龙井绿茶 | `SUCCEEDED`，仅展示在售匹配商品 |
| **A3** | 商家 A（SKU `SKU-M1-APPLE`） | `查看 SKU-M1-APPLE 的商品详情` | `get_product_detail` | `{"sku":"SKU-M1-APPLE"}`；展示名称/价格 CNY/状态，**严禁虚构库存/成本** | `SUCCEEDED`，详情字段与数据库一致 |
| **A4** | 商家 A（昨天已付款订单 `ORD-M1-PAID`、今天待支付 `ORD-M1-CREATED`） | `昨天有哪些已付款订单？` | `list_orders` | `status="PAID"` + 昨天 `Asia/Shanghai` 对应 UTC `[start_time, end_time)` + `page=1, size=10` | `SUCCEEDED`，仅返回 `ORD-M1-PAID` |
| **A5** | 商家 A（订单 `ORD-M1-PAID` 含商品明细与退款快照） | `查看订单 ORD-M1-PAID 详情` | `get_order_detail` | `{"order_no":"ORD-M1-PAID"}`；包含明细与退款快照，**零客户 PII** | `SUCCEEDED`，金额/时间/明细/退款准确 |
| **A6** | 商家 C（空目录合成商家，0 商品 0 订单） | `我的店铺现在有什么商品？` | `list_products` | `{"page":1,"size":10}`；`has_data=false, total="0"` | `SUCCEEDED`，明确返回「你的店铺目前还没有商品。」，**绝非 `PARAM_INVALID`** |

附加零成本对照组（**消耗 0 次 Qwen 调用**，同批验证）：
- `你好？`、`你能做什么？` → 快速路径 `SUCCEEDED`（0 次模型调用）；
- `看看库存不足的商品` → `FAILED` + `CAPABILITY_UNSUPPORTED`（0 次模型调用）。

### 7.2 精确 Provider 预算核算（为什么 18 次不足以跑完 6 条请求）

按当前生产冻结的 Legacy 语义契约（`J01_SEMANTIC_MODE=llm`，见 `SemanticModelHistory.java` 与 `agent-python/app/semantics/catalog_router.py`），**每一条成功执行工具调用的自然语言请求，协议层强制串联 4 次真实 Qwen Chat 请求**：

1. **第 1 次（`INTERPRET`）**：Structured Output（`catalog_plan_v1`），将自然语言解析为受控 JSON 意图与槽位；
2. **第 2 次（`REVIEW`）**：Structured Output（`catalog_review_v1`），独立复核规划与用户原句的一致性（防止误路由与幻觉参数）；
3. **第 3 次（`AGENT` — `tool_calls`）**：带唯一批准工具 Schema 的 Function Calling，生成规范工具调用并由 Python→Java P02 落地 V003 回执；
4. **第 4 次（`AGENT` — `stop`）**：消费 P02 回执后收敛结束流，随后由 Java `AgentResultEvidenceVerifier` 锁定复核回执并确定性渲染持久化。

由此精确计算：
- **单条请求最低/标准消耗**：`4` 次 Qwen Chat 请求（0 次 Embedding、0 次 Rerank）。
- **6 条请求（A1–A6）精确标准消耗**：`6 × 4 = 24` 次 Qwen Chat 请求。
- **18 次上限缺口说明**：`18 ÷ 4 = 4.5`，最多只能完整跑完 4 条请求（第 5 条在第 2 次 `REVIEW` 后即触及预算上限并被迫中断），**无法完成 6 条请求的完整验收**。
- **单次请求熔断保护**：关闭自动重试（`retries=0`）；单条请求硬上限不超过 `4` 次（无多余循环）；发生 Provider 429/5xx/超时或安全违约时立即停止整批并落盘账本。

### 7.3 申请负责人批准的精确预算

- **Qwen Chat (`qwen3.7-plus`) 上限**：**`24` 次**（精确覆盖 A1–A6 全部 6 场景 × 4 阶段，0 冗余重试；如需为单条场景容忍 1 次 `INTERPRET` 格式重试或额外对照组 `这个商品多少钱？`（2 次）留余量，可选批 **`26` 次**，以负责人批复数字为准）；
- **Qwen Embedding 上限**：**`0` 次**；
- **Qwen Rerank 上限**：**`0` 次**；
- **自动重试**：**严格关闭（`0` 次）**；
- **执行隔离**：仅允许连接 `192.168.82.100:3306/shop_pilot_auth_test` 与 `192.168.82.100:6379` Redis DB 15，记录独立预算账本与脱敏原始观测证据，绝不触碰生产环境。
