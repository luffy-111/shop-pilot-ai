# Phase 12 Lite-05C · Demo 演示数据日期保鲜与工作台收口报告

日期：2026-12-24
分支：`feat/phase12-lite-05c-demo-workbench`（基于 `main` `80f1a2c9833822639991a346187f5865fadb4e4c`）
阶段状态：`CLOSED`（开发及集成验收完成，生产 Demo 未开放）

## 最终集成验收

[PR #15](https://github.com/luffy-111/shop-pilot-ai/pull/15) 已通过标准合并提交 [`01cc30be5c8e96153452e8dd2cdfa0634a1d383a`](https://github.com/luffy-111/shop-pilot-ai/commit/01cc30be5c8e96153452e8dd2cdfa0634a1d383a) 集成至 `main`。[main 自动 Offline #60](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51578016735/job/159412776914) 通过，A–D 及 P1-01、P1-02 均已关闭。该 SHA 是代码验收基线，后续交接文档另走 PR。生产仍沿用 `v1.1.0` 发布记录，本轮未部署或连接生产。

- 审查版本为 `3c7c5a60b7305f7c7800cb5209f4217399ce1e3b`。合并提交的第一父提交为 `80f1a2c9833822639991a346187f5865fadb4e4c`，第二父提交为上述审查版本。保留原分支和 5 个提交，合并前后审查内容一致，文件树均为 `759706b060cd76589aba3f4d5f8daa3936359585`。
- 合并前 [Quick + Contracts #58](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51575837532) 和 [完整 Offline #59](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51576119952) 均通过。P1-01 要求独立确认目标数据库，P1-02 在幂等返回前拒绝未来订单或退款时间。两项修复均已通过独立审查。
- 合并后 `push` 触发 Run `51578016735`，Job `159412776914`。Offline 套件耗时 221.76 秒，退出码 0。Job 日志首尾跨度约 308 秒（UTC 11:44:32 至 11:49:40）。Python 5279 通过，保留 6 KNOWN、2 OBSERVE，Python TCP 15、Java 2563、前端单测 15 全部通过，前端构建通过。下文的浏览器和隔离库结果来自开发阶段，合并时未重复执行。

---

## 一、交付总览

| 任务 | 内容 | 优先级 | 状态 | 对应提交 |
| --- | --- | --- | --- | --- |
| A | Demo 合成经营数据安全日期刷新 CLI（`DemoSeed refresh`） | P1 | 完成 | `feat: 实现 Demo 合成经营数据安全日期刷新` |
| B | Demo 工作台四步体验路径与访客隐私边界收口 | P1 | 完成 | `feat: 收口 Demo 工作台访客体验` |
| C | 今日共享提问额度只读接口与前端快照展示（`GET /api/v1/demo/quota`） | P2 | 完成 | `feat: 增加 Demo 共享提问额度只读展示` |
| D | 四组推荐问法与离线端到端验收、文档与截图收口 | P1 | 完成 | 本报告及测试回归 |

---

## 二、任务 A：Demo 合成经营数据日期保鲜

### 1. CLI 命令与使用边界

复用现有非 Web 独立 CLI `com.shoppilot.demo.DemoSeed`，新增独立 `refresh` 子命令：

```sh
# 必须通过独立环境变量 DEMO_EXPECTED_DATABASE 显式指定预期目标数据库名称（不允许从 DEMO_JDBC_URL 自动提取）
export DEMO_EXPECTED_DATABASE="shop_pilot_lite02_test"

# 默认只读预览（等价于 --dry-run，不执行任何 UPDATE 并强制回滚只读事务）
java -cp "target/classes:$(cat target/demo-classpath.txt)" com.shoppilot.demo.DemoSeed refresh
java -cp "target/classes:$(cat target/demo-classpath.txt)" com.shoppilot.demo.DemoSeed refresh --dry-run

# 显式确认写入
java -cp "target/classes:$(cat target/demo-classpath.txt)" com.shoppilot.demo.DemoSeed refresh --apply
```

- **保留既有 `DemoSeed seed` 契约**：重跑 `DemoSeed seed` 仍仅核验身份与密码并幂等返回 `(merchant_id, user_id)`，不会刷新任何历史日期；`seed` / `index` 命令契约不变。
- **使用条件与禁止边界**：
  - 复用受保护数据源环境变量 `DEMO_JDBC_URL`、`DEMO_DB_USER`、`DEMO_DB_PASSWORD`，并要求独立提供 `DEMO_EXPECTED_DATABASE` 显式确认目标库名（不允许从 JDBC URL 提取同一个库名充当确认值）；缺失、空白、含首尾空格或与实际 `SELECT DATABASE()` 不精确匹配时，无论 `--dry-run` 或 `--apply` 均立即安全退出，零业务 `UPDATE`。
  - 不在命令行传递密码，不在日志打印凭据；不新增公开 HTTP 刷新接口，不允许访客触发刷新，不新增后台定时任务，不在应用启动时隐式刷新。
  - 本阶段仅在一次性隔离 MySQL 8 实例及 Osaka 专库 `shop_pilot_lite02_test` 完成验收，**未在生产环境执行**。

### 2. 日期锚点与幂等策略

- **业务时区与目标锚点**：
  - 遵守 `StatisticsQuery.BUSINESS_ZONE = Asia/Shanghai`（UTC+8）与数据库 UTC `DATETIME(3)` 契约。
  - 设当前上海自然日为 `D = now.atZone(Asia/Shanghai).toLocalDate()`，目标最新下单锚点固定为：
    `targetAnchor = D 00:00:00.000 Asia/Shanghai - 1 hour = (D - 1) 23:00:00.000 Asia/Shanghai = (D - 1) 15:00:00.000 UTC`。
- **关键不变量**：
  - **同周期固定与幂等**：同一上海自然日内 `targetAnchor` 恒定，不依赖单次执行的毫秒级时钟；连续执行 `--apply` 时若 `currentAnchor >= targetAnchor` 且全部现有业务事件不晚于当前可信时钟，返回 `NOOP_UP_TO_DATE`（`shift_ms=0`，更新 0 行）。
  - **异常未来时间前置拦截（PR #15 Review Fix P1-02）**：在 `NOOP_UP_TO_DATE` 提前返回之前，先核验现有全部订单与退款事件的最大时间 `maxEventAt <= now`；任何晚于当前可信时钟的未来订单或未来退款事件一律安全拒绝并零写入，绝不因 `shiftMillis <= 0` 绕过拦截返回正常幂等状态。
  - **禁止向过去回拨**：当日刚执行 `seed` 产生的合法新鲜数据（最新订单晚于昨日 `23:00` 锚点、但全部事件 `<= now`），刷新安全返回 `NOOP_UP_TO_DATE`，绝不向过去回拨。
  - **零未来时间**：`DEMO-0` 至 `DEMO-359` 及 35 笔退款平移后的全部事件均不晚于 `D 00:00:00 Asia/Shanghai <= now`。
  - **完整统计覆盖**：`DEMO-0` 至 `DEMO-11` 完整落入昨日 `[D-1 00:00, D 00:00)`（含 8 笔已付款/已完成订单与 1 笔成功退款 `RF-4`），全部 360 笔订单覆盖 `(D-30) 01:00` 至 `(D-1) 23:00 Asia/Shanghai`，保证昨日、默认近 7 个完整自然日及近 30 日均有有效经营样本。
- **平移范围与数据库 `updated_at` 行为披露**：
  - 原子平移 `orders` 表的 `ordered_at`、`paid_at`、`completed_at`、`cancelled_at` 与 `refund` 表的 `requested_at`、`succeeded_at`（使用 `TIMESTAMPADD(MICROSECOND, ?, col)` 精确保持毫秒精度、`NULL` 语义及各事件先后顺序）。
  - **自动更新时间字段说明**：`V001` 中 `orders.updated_at` 与 `refund.updated_at` 定义为 `ON UPDATE CURRENT_TIMESTAMP(3)`。因此仅在 `--apply` 实际执行 `UPDATE` 时，MySQL 会在 UTC 会话下自动更新被平移订单与退款行的 `updated_at`；`orders.created_at`、`refund.created_at` 保持不变；在 `--dry-run` 或同周期 `NOOP_UP_TO_DATE` 时不执行任何 `UPDATE`，`updated_at` 亦不变化；`product`、`order_item`、`merchant`、`sys_user` 及所有非目标表的 `updated_at` 均不受影响。

### 3. 安全校验与事务并发边界

- 事务首步执行 `SET time_zone = '+00:00'` 并校验 `SELECT DATABASE(), @@session.time_zone`（非空库名 + UTC 会话）及 `demo_reservation` 表存在。
- 复用 `DemoPolicy.lock()` 同序商家行锁（`--apply` 使用 `FOR UPDATE`，`--dry-run` 使用 `FOR SHARE` 且显式 `tx.setRollbackOnly()`）：
  - 精确核验 `merchant_code='SHOPPILOT_DEMO'`、店铺名 `拾味轻食 · Demo 店`（无同名冲突）、状态 `ACTIVE`；
  - 精确核验 `username='demo'` 绑定到同一 `merchant_id`、`role='MERCHANT_ADMIN'`、`status='ACTIVE'`；
  - 校验 Demo 商家下 `agent_execution.status='RUNNING'` 数量必须为 `0`，存在活跃执行时安全拒绝；
  - 精确核验 36 件确定性商品 SKU（`D1-1`..`D6-36`）、360 笔订单（`DEMO-0`..`DEMO-359` 及状态/时间顺序不变量，且 `DEMO-0` 为最新记录）、360 条明细（1:1 匹配预期商品与数量 1）、35 笔退款（`RF-4`..`RF-344` 与对应订单归属及时间顺序）；缺失、额外记录或冲突一律拒绝且不自动修复；
  - 严禁修改 `demo_reservation`、`agent_model_dispatch`、`agent_execution`、`chat_message`、`conversation`、`knowledge_document`、商品/订单金额与状态以及普通商家任何数据。

### 4. 数据刷新前后对比（Osaka 隔离专库 `shop_pilot_lite02_test` 实测）

隔离标记核验：`demo_test_guard = lite02_a0375c2_5ac77b`，独立 Redis DB 15 `terminal-it-guard = lite02_a0375c2_5ac77b`（一致）。

| 指标 | 刷新前（Before） | `--dry-run` 后 | `--apply` 第 1 次后 | `--apply` 第 2 次（幂等） |
| --- | --- | --- | --- | --- |
| Demo 商家 / 用户 ID | `1 / 1` | `1 / 1` | `1 / 1` | `1 / 1` |
| 商品 / 订单 / 明细 / 退款数 | `36 / 360 / 360 / 35` | `36 / 360 / 360 / 35` | `36 / 360 / 360 / 35` | `36 / 360 / 360 / 35` |
| 订单时间范围（UTC） | `2026-11-20 05:57:05 .. 2026-12-20 03:57:05` | 未变化（`updated=0`） | `2026-11-23 17:00:00 .. 2026-12-23 15:00:00` | 未变化（`NOOP_UP_TO_DATE`） |
| 退款时间范围（UTC） | `2026-11-21 12:22:05 .. 2026-12-19 20:27:05` | 未变化（`updated=0`） | `2026-11-24 23:25:00 .. 2026-12-23 07:30:00` | 未变化（`NOOP_UP_TO_DATE`） |
| 订单总额 / 实付总额 / 退款总额（CNY） | `6791.50 / 5433.20 / 679.15` | 不变 | `6791.50 / 5433.20 / 679.15` | 不变 |
| 昨日（`2026-12-23` 上海）销售额 / 付款单 | 无样本（最新单在 12-20） | — | `64.00 / 8 笔` | 不变 |
| 默认近 7 天销售额 / 付款单 / 退款笔数 | — | — | `856.80 / 66 笔 / 8 笔`（Top5=5） | 不变 |
| 近 30 天销售额 / 付款单 | — | — | `5433.20 / 288 笔` | 不变 |
| 普通商家（`OTHER`）数据 | `merchants=1, orders=0` | 不变 | `merchants=1, orders=0` | 不变 |
| V005 预留 / V006 派发 / 对话 / 执行 / 活跃执行 | `6 / 0 / 16 / 9 / 0` | 不变 | `6 / 0 / 16 / 9 / 0` | 不变 |
| Redis DB 15 键数 | `1`（仅守卫键） | — | `1`（测试会话全部登出清理） | `1` |

---

## 三、任务 B & D：Demo 工作台体验收口与推荐问法

- **黑白极简视觉延续**：完全复用既有设计变量（`--line`、`--panel`、`--accent`、`--muted` 等）与布局组件，无新 UI 框架、无浮夸装饰或动画，桌面与移动端均适配（验证 6 组移动端/横屏视口无遮挡无横向溢出）。
- **四步可点击体验路径**（`MerchantLayout.vue`，仅在 `auth.isDemo && route.name === 'dashboard'` 展示）：
  1. `01 查看经营概览` → `/overview`（销售趋势、退款汇总与商品排行）
  2. `02 浏览商品 · 订单与退款` → `/products` 与 `/orders`（36 件合成商品、订单明细与退款记录）
  3. `03 体验 Agent 经营问答` → `/assistant?sample=sales`（仅预填不自动发送）
  4. `04 体验 RAG 知识库问答 · 知识库` → `/assistant?sample=knowledge` 与 `/knowledge`（仅预填不自动发送）
- **隐私与访问边界文案**：统一强调「拾味轻食合成数据只读 · 每日额度共享 · 对话历史仅本次登录可见，重新登录不继承 · 请勿输入隐私或真实凭证」，彻底杜绝旧版「所有访客共享对话历史」文案；非 Mock 模式下明确提示「真实模型与索引未开放，当前仅可预览问法」，继续阻止按钮及回车发送。
- **四组核心推荐问法与空会话优化**：保留已验收的 4 组问法（`我的店铺现在有什么商品？`、`我最近有哪些订单？`、`昨天的销售额是多少？`、`知识库：本店的退货规则是什么？`）；访客首次以隔离会话进入经营助手且当前 0 会话时，可直接看到 4 组示例按钮（点击新建本次会话并预填草稿，不自动发送）；Demo 知识库空态提示已区分普通商家与只读 Demo 访客。
- **普通商家与系统管理员零影响**：所有 Demo 横幅、四步指引、额度请求与提示严格受 `auth.isDemo` 控制，普通商家与 `SYSTEM_ADMIN` 布局、路由、查询、Agent 与知识库上传/重索引权限完全不变。

---

## 四、任务 C：今日共享提问额度只读展示

- **新增最小只读接口**：`GET /api/v1/demo/quota`（详见 [API 契约第 20 节](API.md#20-phase-12-lite-05c--demo-共享提问额度只读查询)）：
  - 必须通过 `LoginAuthFilter` 认证 + `DemoPolicy` 四重绑定校验（普通商家返回 `403 EXECUTION_SCOPE_DENIED`，`SYSTEM_ADMIN` 返回 `403 MERCHANT_SCOPE_REQUIRED`，未登录返回 `401 AUTH_REQUIRED`，携带任意 Query 参数或 Body 返回 `400 PARAM_INVALID`）。
  - 在 `REPEATABLE_READ` 只读事务（5 秒超时）中仅执行 `SELECT COUNT(*) FROM demo_reservation WHERE merchant_id=? AND user_id=? AND day_cn=?`（按 `Asia/Shanghai` 当日），**不加写锁、不产生预留、不暴露其他访客身份/对话/执行或内部费用（`cost_fen`/`daily_fen`/`chat_calls`）**。
  - 返回服务端有效配置 `daily_questions_limit`（前端绝不硬编码）、`used_questions`、`remaining_questions`、`business_date`、`time_zone="Asia/Shanghai"`、`shared=true` 与 `snapshot_at`（ISO 8601 毫秒 UTC `Z`）。
  - 仅数据库/事务基础设施故障映射 `503 DATA_SERVICE_UNAVAILABLE`。
- **前端展示与无轮询设计**：
  - 仅 `auth.isDemo` 时于进入工作台拉取一次快照，并在 Demo 发送完成后单次刷新，并提供手动「刷新额度」按钮，无高频定时轮询。
  - 明确区分正常（`今日共享提问额度：剩余 N / M 次`）、耗尽（`剩余 0 / M 次（今日共享额度已满）`）与不可用（`今日共享提问额度：暂不可用`，绝不误显示为 `0` 或无限额度），并注明全部访客共享、查询时快照及并发/费用/安全门禁仍可能拦截。

---

## 五、验收结果与边界说明

### 1. 隔离环境与自动化回归统计

| 检查项 | 实际结果 | 说明 |
| --- | --- | --- |
| 一次性隔离 MySQL 8.0.46 IT | **PASS** | `DemoSeedRefreshIT`（14 项刷新场景 + P1-01/P1-02 全绿）+ `DemoSeedIT`（原有 seed/多租户/V005 全绿）+ 真实 CLI `DEMO_EXPECTED_DATABASE` 缺失/错误/匹配校验，实例运行后已销毁 |
| Osaka `shop_pilot_lite02_test` + Redis DB 15 | **PASS** | `refresh --dry-run` / `--apply` / 二次幂等 + Spring Boot 实时 HTTP 校验（`GET /api/v1/demo/quota` 200/403/400、刷新后 7d/昨日/30d 统计、双访客隔离与退出重登 404） |
| 本地 Quick | **PASS** | Python `259 passed, 6 known, 2 observed`，Java `36 passed`，Frontend Unit `15 passed` |
| 本地 Contracts | **PASS** | Python `111 passed`，Java `14 passed` |
| 本地完整 Offline | **PASS** | Python `5279 passed, 6 known, 2 observed`，TCP `15 passed`，Java `2563 passed`，Frontend Unit `15 passed`，Frontend Build `PASS` |
| 本地 Playwright 浏览器验收 | **PASS** | `114 passed`（覆盖 4 种 `VITE_DEMO_ENABLED` 生产构建、四步路径、额度正常/耗尽/不可用重试、6 种移动视口、普通商家零泄漏与全量既有回归）+ 10 张关键视觉截图 |

### 2. 四步推荐体验实际离线测试覆盖边界

| 体验步骤 | 已验证：浏览器预填 / UI | 已验证：本地 Mock 回答 | 已验证：真实隔离数据库统计 / 查询 | 尚未执行（需独立授权） |
| --- | --- | --- | --- | --- |
| 01 查看经营概览 | Playwright 校验概览页、四步路径、额度快照、空态/错态与移动端布局 | 前端 Mock 经营统计展示 | 一次性 MySQL 8 IT 与 Osaka `shop_pilot_lite02_test` 实时 Spring Boot 校验刷新后默认 7 日 / 昨日 / 30 日销售与退款统计及 Top5 | 生产库刷新与公网展示 |
| 02 浏览商品、订单与退款 | Playwright 校验列表、筛选、分页与详情抽屉（含明细与退款） | 前端 Mock 商品/订单数据 | Osaka `shop_pilot_lite02_test` 实时 Spring Boot 校验 36 商品 / 360 订单 / 明细 / 35 退款只读查询 | 生产库初始化后只读核验 |
| 03 体验 Agent 经营问答 | Playwright 校验跳转 `/assistant?sample=sales` 仅预填不自动发送、非 Mock 禁止发送与回车拦截 | 前端本地 Mock 流式模拟回答与额度联动刷新；Python/Java 离线回归使用 FakeProvider / MockTransport | 无真实模型调用；双访客会话隔离、V005 预留与 `GET /api/v1/demo/quota` 已在隔离 MySQL + Redis DB 15 实测 | 真实 DeepSeek Chat 出站、真实工具调用端到端与真实供应商账单核对 |
| 04 体验 RAG 知识库问答 | Playwright 校验跳转 `/assistant?sample=knowledge` 仅预填不自动发送、知识库页隐藏写操作与 Demo 只读空态 | 前端本地 Mock 引用展示；Python/Java 离线回归使用 Fake Qdrant / MockTransport 与 P05 来源核验 | Osaka `shop_pilot_lite02_test` 校验知识库写接口 `403` 拦截（当前 Demo 文档数为 `0`） | 6 篇合成文档通过 `DemoSeed index` 写入真实 Qwen Embedding + Qdrant 及真实召回/引用/拒答验收 |

### 3. 离线验收与真实验收的严格区分

- 本阶段全部验收均在**离线 Mock、FakeProvider / MockTransport 与隔离 MySQL 8 / Redis DB 15** 上完成；真实 DeepSeek Chat、Qwen Embedding、Rerank 出站调用均为 **`0`**。
- 本阶段**不构成**真实 DeepSeek Agent 计费验收，也**不构成** 6 篇合成知识文档的真实 Qwen Embedding / Qdrant RAG 验收。

### 4. 剩余生产开放阻塞项

1. **Embedding 跨进程持久化防重**（Lite-05C 归档时尚未纳入 `V006`；后续已于 2026-12-25 在 **Lite-04C-02** 通过 `V007`/`V008` 与 [PR #17](https://github.com/luffy-111/shop-pilot-ai/pull/17) 合并提交 `f31c28b7a683c931d7c74dc3fb5614b3ef2c1e43` 完成并关闭，详见 [Lite-04C-02 报告](PHASE12_LITE04C_02_REPORT.md)）。
2. **真实供应商分词及费用硬上界证明、真实账户额度及计费验收、真实 DeepSeek Agent 与真实 Qwen Embedding 验收**（均属下一阶段 `Lite-04C-03` 边界，尚未获独立授权）。
3. **6 篇 Demo 合成知识文档真实索引**（`DemoSeed index` 写入 Qdrant 及真实 RAG 召回、引用与租户隔离验收）尚未获独立授权。
4. **生产数据库 `V005–V008` 迁移、生产派发写入端版本一致性保障、后端制品升级、生产 `DemoSeed seed`/`refresh`/`index`、以及公网 Demo 开放（`VITE_DEMO_ENABLED=true`）与新版本发布**均未授权且未执行；当前生产版本维持 `v1.1.0`。
