# ShopPilot AI — Phase 12 Lite-05A Demo 账号端到端交付审计报告

日期：2026-12-23  
审计模式：只读审计（不修改业务代码、不修改测试代码、不修改数据库、不切换或修改 Git 分支、不操作生产环境、不调用真实模型）  
目标：全面评估当前 Demo 产品端到端交付就绪度，明确已完成能力、缺口、P0/P1/P2 问题与可执行开发路线。

---

## 一、Git 基线与保护核验

经 `git status --short --branch` 与 `git rev-parse` 核实，所有受保护分支与标签均原样保留、未作切换或修改：

| 引用 | 核验 SHA | 状态 |
| --- | --- | --- |
| 当前分支 `fix/phase12-lite-04c-cross-worker-dispatch-guard` | `7493770d61ba4d1e7a460f9ed6581a54fda913bd` | 原样保留（本轮仅新增本审计文档，不提交改动该分支 HEAD） |
| `main` | `08d492688160f5b8cd59620efa354102883c47dd` | 未变动 |
| Lite-04B 分支 `fix/phase12-lite-04b-offline-cost-guard`（Draft PR #10） | `70b41fd59ff0950ba05ff6cdd38fa7946d62a825` | 保持 Draft，未变动 |
| 正式标签 `v1.1.0` | `c7ab81cb007170d0c6aa7984d4fbef9957b5b12c`（指向 `cd6f2fb`） | 未变动 |

---

## 二、五大维度深度审计结果

### 1. Demo 商家与账号（实现状态：工程就绪，生产未部署）

- **商家与用户初始化**：[DemoSeed.java](file:///d:/Project/shop-pilot-ai/backend-java/src/main/java/com/shoppilot/demo/DemoSeed.java) 已实现独立非 Web CLI（`DemoSeed seed`），在显式 UTC 会话与单事务内以 `FOR UPDATE` 行锁检查 `merchant_code='SHOPPILOT_DEMO'`（店铺名：`拾味轻食 · Demo 店`）和 `username='demo'`（显示名：`演示访客`，角色：`MERCHANT_ADMIN`，状态：`ACTIVE`）。
- **认证体系说明（重要架构澄清）**：项目遵循第一版冻结规范（见 [AGENTS.md](file:///d:/Project/shop-pilot-ai/AGENTS.md)），**不使用 JWT 与 Refresh Token，也不开放自助注册**。采用 **2 小时有效期、多设备独立随机 Bearer Token + Redis 仅存 SHA-256 摘要键**（[LoginSessionService.java](file:///d:/Project/shop-pilot-ai/backend-java/src/main/java/com/shoppilot/backend/service/LoginSessionService.java)、[AuthController.java](file:///d:/Project/shop-pilot-ai/backend-java/src/main/java/com/shoppilot/backend/controller/AuthController.java)），Demo 账号完全复用该认证链路，支持独立登录（`POST /api/v1/auth/login`）与幂等退出（`POST /api/v1/auth/logout`）。
- **密码与凭证安全**：`DemoSeed` 强制要求交互式终端 `System.console().readPassword()` 无回显输入，校验长度 `>= 12` 字符且 `<= 72` UTF-8 字节，使用 `BCryptPasswordEncoder(12)` 哈希入库并在 `finally` 中擦除字符数组；源码、SQL、前端与日志均无明文密码或哈希。
- **防重复初始化与防冒充**：重跑 `DemoSeed seed` 时先锁行核对商家编码、店铺名、用户名、角色、状态与既有 BCrypt 密码哈希，完全匹配才幂等返回原有 `(merchant_id, user_id)`；若存在同名冲突或密码不匹配则立即回滚报错，不会重复创建账号。
- **后端四重身份与权限绑定**：[LoginAuthFilter.java](file:///d:/Project/shop-pilot-ai/backend-java/src/main/java/com/shoppilot/backend/common/auth/LoginAuthFilter.java) 结合 [DemoPolicy.java](file:///d:/Project/shop-pilot-ai/backend-java/src/main/java/com/shoppilot/backend/service/DemoPolicy.java) 强制核验：`merchant_code='SHOPPILOT_DEMO'` + `username='demo'` + 外部配置 `demo.merchant-id` 与 `demo.user-id` 同时精确匹配 + 角色为 `MERCHANT_ADMIN`。默认配置 `0 / 0` 时保留账号无法访问任何业务接口（fail-closed）。

### 2. 数据库迁移与 DemoSeed（实现状态：V001–V006 代码完备，生产仅至 V004）

| 迁移文件 | 内容概要 | 隔离测试库 `shop_pilot_lite02_test` | 生产库 `shop_pilot_v1_release` |
| --- | --- | --- | --- |
| `V001__initial_schema.sql` | 基础表（商家、用户、商品、订单、明细、退款、会话、消息、执行、知识文档等） | 已应用 | 已应用 |
| `V002__add_execution_source.sql` | `agent_execution.execution_source` | 已应用 | 已应用 |
| `V003__add_agent_tool_receipt.sql` | `agent_tool_receipt` 工具调用幂等回执 | 已应用 | 已应用 |
| `V004__add_trusted_turn_context.sql` | 可信多轮上下文与语义计划字段 | 已应用 | 已应用 |
| `V005__demo_reservation.sql` | `demo_reservation`（Demo 每日/单次预留表） | **已应用** | **未应用** |
| `V006__add_agent_model_dispatch.sql` | `agent_model_dispatch`（跨 Worker 模型派发防重表） | **已应用** | **未应用** |

- **DemoSeed 数据规模与幂等性**：首次执行 `DemoSeed seed` 写入：
  - **36 件商品**（6 大类：`沙拉 / 轻食碗 / 三明治 / 汤品 / 果茶 / 小食`，SKU `D1-1` 至 `D6-36`，含 1 件 `0.00` 元试吃装）；
  - **360 笔订单**（`DEMO-0` 至 `DEMO-359`，每商品 10 笔，覆盖 `CREATED / CANCELLED / PAID / COMPLETED` 4 种状态，按生成时刻 UTC 向前每 2 小时分布约 30 天）；
  - **360 条订单明细**（每笔订单 1 条明细，数量 1）；
  - **35 笔退款**（`RF-*`，状态 `SUCCEEDED`，原因为 `演示退款`）；
  - **3 条预置合成对话**（标题带 `【预置示例】`，回答明确标注 `【合成示例，未调用模型】`，不伪造用量或引用）。
- **发现的缺口（P1）**：`DemoSeed` **没有数据日期滚动刷新（refresh）或受控重置机制**。若 Demo 账号上线超过 30 天，既有 360 笔订单将全部落出「近 7 天 / 近 30 天」默认时间窗，导致经营概览默认视图显示为空或 0。

### 3. Demo 业务闭环（实现状态：只读查询与统计完整，全平台无商品/退款写操作）

经核查全部 Java Controller 与前端视图，明确区分「实际可操作」与「只读展示 / 未实现」：

| 业务模块 | 后端实际端点 | Demo 账号权限 | 真实能力边界说明 |
| --- | --- | --- | --- |
| 登录与退出 | `POST /api/v1/auth/login`、`POST /api/v1/auth/logout`、`GET /api/v1/users/me`、`GET /api/v1/merchants/me` | 允许 | 完整可用，含 72 字节密码校验与多设备会话注销 |
| 商品管理 | `GET /api/v1/products`、`GET /api/v1/products/{id}` | 只读允许 | **支持名称搜索、状态筛选、分页与详情抽屉**；**全平台无商品创建/编辑/删除 API** |
| 订单管理 | `GET /api/v1/orders`、`GET /api/v1/orders/{id}` | 只读允许 | **支持订单号/状态/日期筛选、分页与详情抽屉（含订单明细与退款列表）**；无创建/改单 API |
| 退款管理 | 嵌入 `GET /api/v1/orders/{id}` + 统计 `GET /api/v1/analytics/refund-summary` | 只读允许 | **无独立退款列表页面，无发起/审批退款写 API**；仅可在订单详情查看退款明细、在经营概览看退款汇总 |
| 经营统计 | `GET /api/v1/analytics/{sales-summary,top-products,refund-summary}` | 只读允许 | 完整可用：销售额、已付款订单数、退款金额/笔数、趋势图、热销商品榜与自定义日期区间 |
| 知识库管理 | `GET /api/v1/knowledge/documents[/{id}]`；写接口 `POST` / `POST /{id}/reindex` | **仅只读** | 后端 `DemoPolicy` 拒绝上传与重建索引，前端同步隐藏上传/重试按钮 |
| 经营助手 | `GET/POST /api/v1/conversations`、`GET .../messages`、`POST /api/v1|v2/chat/stream`、`GET .../agent-executions/{id}` | 允许（受限） | 受每日提问数（8）、单次 Chat 上限（4）、工具上限（2）、并发（2）与预算（500 分）保护 |

> **关键产品取舍提示**：共享 Demo 账号设计为**业务只读**属于有意安全边界（避免访客篡改或污染其他访客看到的共享数据）。若产品演示目标希望访客能「查询商品、订单、退款明细并看经营统计」，当前业务闭环已满足；若希望访客「新建/编辑商品或操作退款」，则属于全平台尚未实现的业务写功能，且共享 Demo 需先解决数据污染/重置策略。

### 4. 前端 Demo 体验（实现状态：核心入口与横幅已就绪，细节待增强）

- **`VITE_DEMO_ENABLED` 门禁**：[LoginView.vue](file:///d:/Project/shop-pilot-ai/frontend/src/views/auth/LoginView.vue) 通过 `showDemoEntry = isLocalMock || import.meta.env.VITE_DEMO_ENABLED === 'true'` 严格控制登录页「体验演示账号」按钮（生产当前 `VITE_DEMO_ENABLED=false`，未开放）。
- **登录引导**：点击「体验演示账号」自动填入 `username = 'demo'` 并清空密码，显示提示「请输入简历中提供的演示密码。历史记录共享，请勿输入隐私信息。」
- **工作台 Demo 提示**：[MerchantLayout.vue](file:///d:/Project/shop-pilot-ai/frontend/src/layouts/MerchantLayout.vue) 通过 `auth.isDemo`（`username === 'demo' && merchant_code === 'SHOPPILOT_DEMO'`）在页面顶部渲染 `DEMO 演示环境` 横幅，说明模拟数据、只读边界、共享历史及额度耗尽后可查看「预置示例」。
- **路由守卫、认证、空态/错态与移动端**：路由守卫严格区分 `MERCHANT_ADMIN` 与 `SYSTEM_ADMIN`；所有业务页均具备 `ViewState` 加载/空数据/错误重试态；移动端底部导航与抽屉适配已在 `FRONTEND_REDESIGN_RELEASE_REPORT.md` 公网验收通过。
- **体验缺口（P2）**：
  1. 顶部横幅与助手页未展示**今日剩余提问次数**，访客仅在触发 `429` 后通过 `useAssistant.ts` 的 429 提示感知额度用尽。
  2. 首次进入工作台默认落在经营概览，无一键直达「4 步推荐体验路径（看概览 → 查商品/订单 → 问 Agent → 问知识库）」的轻量引导。
  3. 知识库列表页对 Demo 账号目前若无文档（尚未执行 `DemoSeed index`），将显示空态，需要索引完 6 篇文档后再开放入口。

### 5. Agent 与 RAG（实现状态：代码与离线/跨进程安全完备，真实出站验收未开启）

- **Agent 工具链**：[tool_registry.py](file:///d:/Project/shop-pilot-ai/agent-python/app/workers/tool_registry.py) 已完整注册 6 项能力：5 项 P02 业务只读工具（`get_sales_summary`、`list_products`、`get_product_detail`、`list_orders`、`get_order_detail`）+ 1 项知识库检索能力（`search_store_knowledge`）。生产正式商家 `qiang` 已开启真实 DeepSeek `deepseek-flash` 工具调用与「知识库：」前缀稠密检索。
- **Demo 专属费用与防重保护**：
  - Java `DemoPolicy` + `V005`（单日 8 问 / 100 Chat / 500 分、单次 4 Chat / 2 工具 / 45s / 并发 2）；
  - Lite-04B-R1（PR #10 `70b41fd`）：32 KiB 请求体上限、512 输出上限、严格 JSON 整树去重解析、模型身份核验、逻辑/传输派发审计、`provider_started` 耗时审计与 8/8 分词预检；
  - Lite-04C-01（`7493770`）：`V006` + `ModelDispatchGuardService` + `ModelDispatchClient` 跨 Worker 进程防重门禁（已在真实隔离 MySQL/Redis 双独立 OS 进程通过 9 场景并发验收）。
- **六篇合成知识文档实际状态（P0 阻塞）**：
  - `DemoSeed.DOCS` 定义了 6 篇约 40–50 字的 Markdown 文档：`退货规则.md`、`营业时间.md`、`配送范围.md`、`自提规则.md`、`过敏原提示.md`、`发票说明.md`。
  - **实测证据**：即便在隔离测试库 `shop_pilot_lite02_test` 中，**`knowledge_document` 对 `SHOPPILOT_DEMO` 的记录数仍为 `0`**。`DemoSeed index` 从未针对真实 Qwen `text-embedding-v4` + Qdrant 执行过，6 篇文档的真实分块、向量入库、检索召回与引用核验均未验证。
- **真实供应商出站限制（P0 阻塞）**：Demo 账号在真实 DeepSeek Chat 与真实 Qwen Embedding 链路上的受控计费、真实模型响应校验及 4 组推荐问法端到端验收尚未获得独立出站授权，**不得将既有 Mock/Offline 测试等同于真实 Agent/RAG 验收**。

---

## 三、实际环境只读核验结果

1. **公网生产环境（只读 HTTP 探测，未触碰数据库/配置）**：
   - `GET https://shop.wgqiang.com/` → `HTTP 200`（`length=835`，Vue 前端 `482a59a` 正常，Demo 入口关闭）。
   - `GET https://shop.wgqiang.com/api/v1/users/me` → `HTTP 401`（未登录请求正常拦截，Java 后端 `137b09e` 正常）。
   - 生产库 `shop_pilot_v1_release` 维持 `V001–V004`（15 张表），无 `V005`/`V006`，无 Demo 商家/账号。
2. **隔离测试环境（`dev-server-osaka` 专库 `shop_pilot_lite02_test`，仅执行 `SELECT`）**：
   - `TABLES=18`（含 `V001–V006` 与 `demo_test_guard`）、`DEMO_MERCHANT=1`、`DEMO_USER=1`、`DEMO_PRODUCTS=36`、`DEMO_ORDERS=360`、`DEMO_ORDER_ITEMS=360`、`DEMO_REFUNDS=35`、`DEMO_CONVERSATIONS=16`、**`DEMO_KNOWLEDGE_DOCS=0`**、`DEMO_RESERVATIONS=6`、`MODEL_DISPATCHES=0`、`RUNNING_EXECS=0`。

---

## 四、完整交付矩阵

| 模块 | 已实现 | 自动化验证 | 隔离环境验证 | 生产状态 | 剩余工作 |
| --- | --- | --- | --- | --- | --- |
| **Demo 商家** | 是（`DemoSeed seed` 创建 `SHOPPILOT_DEMO`） | 通过（`DemoSeedIT`、`DemoPolicyTests`） | 已验证（`shop_pilot_lite02_test` 存在 1 条） | 未创建（0 条） | 获授权后在生产升级并执行 `DemoSeed seed` |
| **Demo 账号** | 是（`demo` / `MERCHANT_ADMIN` / BCrypt-12） | 通过（`DemoSeedIT`、`DemoPolicyTests`） | 已验证（存在 1 条，可独立登录） | 未创建（0 条） | 获授权后无回显设置强密码并绑定 `demo.merchant-id`/`user-id` |
| **认证与权限** | 是（2h Redis Bearer Token + `DemoPolicy` 四重绑定，无 JWT） | 通过（`DemoPolicyTests`、`ExecutionGrantServiceTests`） | 已验证（Lite-02 + Lite-04C-01 Grant 撤销拦截） | 正式认证运行中；生产旧版 Java 无最新 Demo 保护 | 升级生产 Java/Python 并核验跨商家隔离与写操作拦截 |
| **演示数据** | 是（36 商品 / 360 订单 / 360 明细 / 35 退款 / 3 预置对话） | 通过（`DemoSeedIT`） | 已验证（`36/360/360/35` 数据完整） | 未写入 | 补充安全的 30 天日期滚动刷新机制（P1），再于生产落库 |
| **商品管理** | 只读查询与详情抽屉（无创建/编辑/删除 API） | 通过（Java `ProductServiceTests` + 前端单测/构建） | 已验证（36 件商品可查） | 正式商家运行中（Demo 未开） | 确认 Demo 维持只读即可（若需写功能需另立全平台需求） |
| **订单管理** | 只读查询与详情抽屉（含明细，无写 API） | 通过（Java `OrderServiceTests` + 前端单测/构建） | 已验证（360 笔订单可查） | 正式商家运行中（Demo 未开） | 确认 Demo 维持只读即可 |
| **退款管理** | 订单详情内退款列表 + 概览退款汇总（无独立页/写 API） | 通过（Java 统计与订单单测） | 已验证（35 笔退款记录完整） | 正式商家运行中（Demo 未开） | 确认只读展示是否满足 Demo 目标；如不足可后续补独立只读列表 |
| **经营统计** | 是（销售额、订单数、退款汇总、趋势图、热销榜） | 通过（Java Analytics 单测 + 前端单测/构建） | 已验证（30 天模拟数据支持聚合） | 正式商家运行中（Demo 未开） | 解决 30 天后数据过期问题（同演示数据刷新） |
| **Agent** | 代码与费用/跨进程门禁完备（6 工具 + `V005` + `V006` + 04B-R1） | 通过（Python `5257` + TCP `15` + Java `2536` + Tokenizer 8/8） | 仅验证 Mock/FakeProvider + 双进程 MySQL/Redis 并发 | 正式商家开启真实 DeepSeek；Demo 未接入 | **P0**：获授权后开展 Demo 真实 DeepSeek 受控计费与 4 问法端到端验收 |
| **RAG** | 链路代码完备；6 篇合成文档仅在 `DemoSeed.DOCS` 源码中 | 仅离线 Mock/假 Qdrant 验证 | **未验证**（`shop_pilot_lite02_test` 文档数 `0`） | 正式商家已开稠密问答；Demo 集合无文档 | **P0**：获授权后执行 `DemoSeed index` 真实 Qwen Embedding 索引与引用/拒答验收 |
| **前端入口** | 是（`VITE_DEMO_ENABLED` 门禁 + 横幅 + 隐藏上传 + 4 示例问法） | 通过（前端 Unit 12 + Build + Playwright Mock） | 未做真实后端联调演示 | 生产构建 `VITE_DEMO_ENABLED=false` | 上线全部门禁通过后以 `VITE_DEMO_ENABLED=true` 构建发布；可选增配剩余额度提示（P2） |

---

## 五、九项产品交付评估与开发规划

### 1. 当前 Demo 产品完成度

- **整体工程代码完成度：约 80%**（账号初始化、权限隔离、只读业务页、经营统计、费用安全护栏、跨 Worker 持久化防重、前端 Demo 开关与横幅均已实现并通过离线/隔离单测）。
- **对外可展示生产就绪度：约 45%**（生产代码版本滞后，PR #10 与 Lite-04C-01 尚未合入 `main`，生产尚未迁移 `V005`/`V006`，Demo 真实 DeepSeek Agent 与 6 篇文档真实 Qwen RAG 均未完成受控实测）。

### 2. 已经能够实际演示的功能（在隔离环境 / 本地联调中）

- 独立 `demo` 账号登录、2 小时会话保持与退出。
- 顶部 `DEMO 演示环境` 横幅及只读/共享提示。
- 「拾味轻食 · Demo 店」36 件商品查询/筛选/详情、360 笔订单查询/筛选/详情（含明细与 35 笔退款记录）、近 30 天经营概览（销售额、退款统计、销售趋势、热销排行）。
- 经营助手查看 3 条「预置示例」对话历史、新建会话、以及在 Mock Provider 下的 4 次调用限额与跨 Worker 防重验证。
- 知识库页面只读浏览（上传与重索引按钮已隐藏且后端 403 拦截）。

### 3. 尚未完成的功能

- **真实 Agent 演示**：Demo 账号在真实 DeepSeek Chat 上的受控计费、工具调用与 4 组推荐问法端到端验收。
- **真实 RAG 演示**：6 篇合成 Markdown 文档通过 `DemoSeed index` 真实写入 Qwen `text-embedding-v4` + Qdrant，并完成「知识库：」前缀问答、引用溯源与越界拒答验收。
- **代码合入与生产升级**：PR #10 与 Lite-04C-01 合入 `main`，生产应用 `V005` + `V006`，升级生产 Java/Python 制品，执行生产 `DemoSeed seed` / `DemoSeed index`，并以 `VITE_DEMO_ENABLED=true` 发布前端。
- **数据保鲜与体验打磨**：Demo 30 天订单日期滚动刷新机制、可选的每日剩余提问额度展示与新手体验引导。
- **业务写操作（需产品定界）**：当前全平台无商品新建/编辑与退款发起/审批写接口；若 Demo 仅做只读展示则无需补齐，若要求可写则需独立立项。

### 4. P0 / P1 / P2 问题列表

- **P0（上线硬阻塞，必须解决）**：
  1. **代码基线未收口**：PR #10（Lite-04B-R1）与 Lite-04C-01 均未合入 `main`，生产运行旧版 `137b09e`/`5a6d480`，不具备 `V005`/`V006` 与最新费用/跨进程护栏。
  2. **Demo 6 篇知识文档从未真实索引**：隔离库 `DEMO_KNOWLEDGE_DOCS = 0`，`DemoSeed index` 真实 Qwen Embedding + Qdrant 链路未验收。
  3. **Demo 真实 Agent + RAG 计费与效果未实测**：真实 DeepSeek Chat 与 Qwen Embedding 出站、Token 账单核对及 4 组核心问法（商品、订单、昨日销售、退货规则）未在受控环境下实测。
- **P1（影响持续对外展示质量，建议上线前或紧随上线解决）**：
  1. **30 天模拟数据过期风险**：`DemoSeed.populate()` 仅首次写入一次，30 天后默认「近 7/30 天」统计逐渐归零，缺少安全、幂等、不破坏历史预留的日期平移刷新工具。
  2. **Demo Embedding 跨进程防重未纳入 `V006`**：当前 `agent_model_dispatch` 保护 Agent Chat；虽然访客无法主动触发索引（仅问答检索），但检索阶段 Embedding 调用仍依赖进程内 `DemoLimits`。
  3. **生产端 `V005`/`V006` 迁移与回滚演练**：需在隔离环境验证 `V001–V004 -> V005 -> V006` 平滑升级与 Demo 禁用秒级回滚。
- **P2（体验优化，不阻塞核心上线）**：
  1. 前端横幅/助手页增加「今日剩余提问次数」只读查询与展示（需新增轻量化只读接口或字段）。
  2. 登录页与工作台增加首次访问者的 30 秒体验指引卡片（推荐点击顺序与 4 个预设问法）。
  3. 明确产品是否需要「独立只读退款列表页」（目前退款仅在订单详情与概览汇总可见）。

### 5. 推荐开发与交付顺序

1. **阶段 A（代码收口，离线）**：ChatGPT 复核并授权合并 PR #10（`70b41fd`）→ 推送并合入 Lite-04C-01（`7493770`）→ 在最新 `main` 跑通完整远端 Offline CI。
2. **阶段 B（Demo 体验与保鲜补强，离线，Lite-05B）**：视需要补充 `DemoSeed` 安全日期滚动刷新 CLI（及可选的 P2 前端体验引导/剩余额度只读展示），在隔离库 `shop_pilot_lite02_test` 验证。
3. **阶段 C（隔离环境真实 Agent + RAG 联验，需单独出站授权）**：在隔离环境获批小额真实密钥额度后，执行 `DemoSeed index`（6 篇文档真实 Qwen Embedding + Qdrant）并实测 4 组推荐问法（真实 DeepSeek Chat + 工具 + RAG 引用 + 真实账单核对）。
4. **阶段 D（生产灰度发布，需生产发布授权）**：备份生产库 → 应用 `V005`/`V006` → 先升 Python 再升 Java（带 `demo.*` 保护但暂未建号）→ 执行生产 `DemoSeed seed` 与 `DemoSeed index` → 验证正式商家 `qiang` 无影响、Demo 权限/限额/RAG 正常 → 最后以 `VITE_DEMO_ENABLED=true` 构建发布前端开放入口。

### 6. 每个阶段的验收标准

- **阶段 A**：`main` 包含 Lite-04B-R1 + Lite-04C-01，远端完整 Offline CI 全绿（保留 6 KNOWN + 2 OBSERVE）。
- **阶段 B**：刷新工具在 `shop_pilot_lite02_test` 重复执行幂等，近 7/30 天经营概览数据非空且不破坏 `demo_reservation` 与正式商家数据；前端/后端离线单测全绿。
- **阶段 C**：隔离环境 6 篇文档全部 `READY`；4 组推荐问法全部返回准确业务数据或带正确引用的知识回答；越界问题正常拒答；实际供应商账单与 `DemoPolicy` 单次 29 分保守上界一致。
- **阶段 D**：生产 `qiang` 与 `shop-root` 回归 100% 正常；TaskForge 无影响；`demo` 账号公网登录、只读业务页、Agent 与 RAG 全部可用；触发每日上限返回友好 429 且历史可读；禁用 `demo` 用户可秒级阻断访问。

### 7. 哪些工作可以离线完成

- PR #10 与 Lite-04C-01 的代码审查、分支合并与远端 Offline CI 验证。
- `DemoSeed` 日期滚动刷新命令设计与单元测试/隔离库测试。
- 前端 Demo 引导优化、剩余额度只读 UI（如立项）与 Playwright Mock 回归。
- 生产迁移脚本（`V005`、`V006`）与回滚 Runbook 预演（在隔离库验证）。

### 8. 哪些工作需要单独授权

- 合并 PR #10、推送 `fix/phase12-lite-04c-cross-worker-dispatch-guard` 与新建/合并 PR。
- 隔离环境真实供应商出站授权（DeepSeek Chat + Qwen `text-embedding-v4`、明确调用次数/总金额上限与合成 6 篇文档正文出站许可）。
- 生产数据库迁移（`V005`、`V006`）、生产 Java/Python 制品升级、生产 `DemoSeed seed` / `DemoSeed index` 执行与生产 `VITE_DEMO_ENABLED=true` 前端发布。

### 9. PR #10 与 Lite-04C-01 的依赖关系

- **严格线性依赖**：`main (08d4926)` → **PR #10 / Lite-04B-R1 (`70b41fd`)** → **Lite-04C-01 (`7493770`)**。
- Lite-04C-01 直接基于 `70b41fd` 构建，复用了 PR #10 引入的 `strict_json.py`、`DemoLimits` 与 `NOT_DISPATCHED` / `DISPATCHED` / `USAGE_VERIFIED` / `BILLING_UNKNOWN` 审计模型。
- **合并顺序**：必须先完成 PR #10 的审查与合并（或在合并 PR #10 后将 Lite-04C-01 变基/直接发起针对 `main` 的新 PR），**禁止跳过 PR #10 直接单独合并 Lite-04C-01**。

---

## 六、最终审计状态

```text
PHASE12_LITE_05A = READY_FOR_REVIEW
DEMO_ACCOUNT_READINESS = PASS
DEMO_BUSINESS_READINESS = PASS
AGENT_DEMO_READINESS = BLOCKED
RAG_DEMO_READINESS = BLOCKED
PRODUCTION_UNCHANGED = PASS
```

> 说明：`DEMO_ACCOUNT_READINESS` 与 `DEMO_BUSINESS_READINESS` 为工程与隔离环境就绪（业务端按 V1.1 现行只读查询与经营统计口径判定，无写入 CRUD 接口）；`AGENT_DEMO_READINESS` 与 `RAG_DEMO_READINESS` 标记为 `BLOCKED`，原因是 6 篇合成知识文档在隔离库仍为 `0` 且尚未获得真实 DeepSeek Chat / Qwen Embedding 受控出站验收授权。
