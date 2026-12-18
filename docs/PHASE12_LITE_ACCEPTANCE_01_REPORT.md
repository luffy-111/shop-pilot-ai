# Phase 12-Lite 验收 01 · MySQL 8.0.46 + Redis 真实隔离专项报告

- 验收日期：2026-12-14（Asia/Shanghai）
- 验收对象：`main` / `1845cf1e5f1c5cfef700ceeadee0654873672afe`
- 环境：Windows 本机独立临时 MySQL 8.0.46 + 独立 Redis 7.4.2，Java 17、Python 3.11，Mock Provider
- 最终结论：**`PHASE12_LITE_ISOLATED_DATABASE_ACCEPTANCE = NOT_PASS`**

> 结论说明：迁移、DemoSeed、Redis 认证、多租户隔离、只读权限、每日额度、并发上限、重复请求保护、服务重启不重置预算等主链路均已实测通过。但发现 1 项可复现的执行终态缺陷、3 项无法在本轮授权范围内完成的 BLOCKED 检查，因此不能给出完整 PASS。详见第 11 节。

---

## 1. Git 基线

| 检查项 | 实测 | 结果 |
| --- | --- | --- |
| 当前分支 | `main` | PASS |
| HEAD | `1845cf1e5f1c5cfef700ceeadee0654873672afe` | PASS |
| 工作区 | 测试开始前 `git status --short --branch` 仅有分支行，无修改、无暂存 | PASS |
| `v1.1.0` 标签 | `cd6f2fb55508e955a7dd1260787baf2ac1c7df9b`，与交接文档一致 | PASS |
| 业务代码修改 | 0（仅新增本报告；测试脚本与证据位于 `runtime-data/acceptance-01/`，被 `.gitignore` 忽略） | PASS |
| Git Commit / Push / Merge / Tag | 均未执行 | PASS |

本报告写入后工作区会出现 1 个新增文档文件，未提交、未推送。

---

## 2. 环境与隔离核实

| 组件 | 实测 | 隔离措施 |
| --- | --- | --- |
| MySQL | **8.0.46**，端口 `33306`，`bind_address=127.0.0.1`，独立临时 datadir，`time_zone=+00:00` | 与主机既有 `MySQL80`（`D:\mysql-9.6`、端口 3306）完全独立；未连接 3306 |
| Redis | **7.4.2**，端口 `36379`，`bind 127.0.0.1`，独立临时目录，仅 DB 15 用于测试 | 独立实例；DB 15 初始 `DBSIZE=0`；未连接任何既有 Redis，未使用 DB 14 |
| Java | OpenJDK **17.0.18**（Microsoft） | 项目既定 JDK 17 |
| Maven | 3.9.15 | 用于构建当前提交 |
| Python | **3.11.9** | 项目 `.venv` |
| Provider | `J01_WORKER_MODE=mock`，`J01_SEMANTIC_MODE=rules`，`SEMANTIC_PLAN_MODE=legacy`，未配置任何 `LLM_API_KEY` | Mock Worker，无真实模型出站 |
| 网络 | Java/Python 仅监听 `127.0.0.1`；测试期间未发现非回环连接 | 未访问 `192.168.82.100`、OCI 或生产 Redis |

补充：

- 本轮 **未使用 Docker**（主机未安装），改为本机独立临时 MySQL/Redis 实例，端口、数据目录、进程均与既有服务分离。
- 数据库名使用已批准的隔离测试库名 `shop_pilot_auth_test`；该库位于本轮新建的临时 MySQL 实例内，不是任何既有实例中的同名库。
- 未执行 `FLUSHDB` / `FLUSHALL`；清理 Redis 时只按本测试前缀 `shop-pilot:auth:login:*`、`shop-pilot:auth:grant:*`、`shop-pilot:auth:grant-execution:*` 使用 `SCAN` + `DEL` 删除本轮自有键。
- 未读取、未写入、未清空任何既有认证测试数据或生产数据。
- 测试用密码均在运行时随机生成，仅经标准输入传给测试驱动；运行期以 Windows DPAPI 加密临时保存，验收结束已删除，未写入源码、命令行参数、Git 文件或日志。

### MySQL 时区表说明（环境限制）

Windows 版 `mysql_tzinfo_to_sql` 对该 MySQL 8.0.46 构建未能解析出 `Asia/Shanghai` 的 transition，初次加载后 `CONVERT_TZ` 返回空/零偏移。为完成 UTC 与上海自然日统计验证，按 `Asia/Shanghai` 在 2026 年固定 `+08:00` 写入单一时区偏移并重启 MySQL：

```sql
UPDATE mysql.time_zone_transition_type SET Offset=28800, Abbreviation='CST' WHERE Time_zone_id=1;
INSERT IGNORE INTO mysql.time_zone_transition VALUES (1,0,0);
```

重启后 `CONVERT_TZ('2026-12-10 00:00:00','+00:00','Asia/Shanghai') = 2026-12-10 08:00:00`，`SET time_zone='Asia/Shanghai'` 与 UTC 差 `08:00:00`。该修正只覆盖 1970 年后的固定 +08:00，不覆盖 1986–1991 年上海夏令时；对 2026 年验收数据无影响。此项属于测试环境准备，不是业务代码变更。

---

## 3. MySQL 8.0.46 迁移

### 3.1 执行方式

在临时实例创建空库 `shop_pilot_auth_test`，按 V001 → V002 → V003 → V004 → V005 顺序执行项目原有迁移。V001 含固定 `USE \`shop_pilot\`;`，按 `DemoSeedIT` 的既有做法，在内存副本中仅把该行目标改为 `shop_pilot_auth_test` 后执行，未修改仓库内迁移文件。

| 迁移 | 结果 |
| --- | --- |
| V001 initial schema | PASS（10 表） |
| V002 execution_source | PASS |
| V003 agent_tool_receipt | PASS |
| V004 trusted_turn_context | PASS（新增 4 表） |
| V005 demo_reservation | PASS（第 16 表） |

> 过程记录：第一次调用 V002–V005 时命令漏加 `-D shop_pilot_auth_test`，MySQL 返回 `ERROR 1046 No database selected`，未产生任何结构变更；补上库名后按序执行成功。该次失败是验收命令参数错误，不是迁移脚本缺陷，原始输出已保留。

### 3.2 结构与约束

| 检查项 | 实测 | 结果 |
| --- | --- | --- |
| 表数量 | 16 | PASS |
| 外键约束 | 36 | PASS |
| CHECK 约束 | 56 | PASS |
| 核心表排序规则（抽查 10 张） | `utf8mb4_0900_ai_ci` | PASS |
| `demo_reservation` 列 | 7 列：execution_id / merchant_id / user_id / day_cn / chat_calls / tool_calls / cost_fen | PASS |
| `demo_reservation` 主键与索引 | PK(execution_id)，`ix_demo_day(merchant_id,user_id,day_cn)` | PASS |
| `demo_reservation` 外键 | `execution_id → agent_execution(id)`；`(merchant_id,user_id) → sys_user(merchant_id,id)` | PASS |
| `demo_reservation` CHECK | `chat_calls 1..6 AND tool_calls 1..5 AND cost_fen > 0` | PASS |
| UTC 会话 | `NOW(3)=UTC_TIMESTAMP(3)`，差值 0 秒 | PASS |

约束实测（事务内回滚，无残留）：

- `merchant.status='BROKEN'` → `ERROR 3819 ck_merchant_status`。
- `product.merchant_id=999999` → `ERROR 1452 fk_product_merchant`。
- `SYSTEM_ADMIN` 带 merchant_id → `ERROR 3819 ck_user_role`。
- 重复 `demo_reservation` 主键 → `ERROR 1062`。
- `chat_calls=7` → `ERROR 3819 demo_reservation_chk_1`。
- `cost_fen=0` → `ERROR 3819 demo_reservation_chk_1`。

V005 非幂等性实测：对同一库重复执行返回 `ERROR 1050 Table 'demo_reservation' already exists`，表结构未变化；确认它是普通 `CREATE TABLE`，没有用 `IF NOT EXISTS` 隐藏结构异常。

---

## 4. DemoSeed 初始化

### 4.1 首次初始化

因自动化终端没有真实 TTY，`DemoSeed.main` 的交互 `System.console()` 分支无法在管道中直接输入密码。本轮采用**仅调用现有 `DemoSeed.seed()` 事务的测试驱动**（`runtime-data/acceptance-01/harness/.../AcceptanceHarness.java`，不属于业务代码、不进入仓库），随机密码经标准输入传入，不落盘、不打印；同时单独验证真实 CLI 在非交互环境下的保护行为。这是本轮与文档命令的唯一执行方式差异，已如实记录。

| 验收项 | 实测 | 结果 |
| --- | --- | --- |
| 首次初始化 | 成功，`merchant_id=3`、`user_id=4` | PASS |
| 商家编码 / 名称 | `SHOPPILOT_DEMO` / `拾味轻食 · Demo 店` | PASS |
| 用户 | `demo`，`MERCHANT_ADMIN`，`ACTIVE` | PASS |
| 商品 | 36 件 | PASS |
| 商品分类 | 6 类（按名称 `·` 后缀分组） | PASS |
| 订单 | 360 笔 | PASS |
| 退款 | 35 笔 | PASS |
| 预置执行 | 3 条，均 `SUCCEEDED` / `CHAT_API` | PASS |
| 预置对话消息 | 6 条（3 会话 × 2） | PASS |
| 知识文档定义 | 源码 `DOCS` 常量 6 篇 | PASS |
| 知识文档入库 | 0（`index` 未执行，原因见第 11 节） | BLOCKED |
| `demo_reservation` | 初始化后 0 行 | PASS |
| 日期范围 | `ordered_at` 覆盖 29 天（2026-11-14 至 2026-12-14，UTC） | PASS |
| 密码哈希 | `$2a$12$...`，长度 60 | PASS |

### 4.2 重复初始化与反例

| 验收项 | 实测 | 结果 |
| --- | --- | --- |
| 第二次初始化 | 返回相同 `merchant_id=3/user_id=4`，商品/订单/退款/会话/执行/消息计数不变 | PASS |
| 商品重复创建 | 否（仍 36 件） | PASS |
| 订单重复创建 | 否（仍 360 笔） | PASS |
| 重跑是否刷新日期 | 否（`ORDER_MIN/MAX` 完全不变） | PASS |
| 错误密码 | `WRONG_PASSWORD_REJECTED` | PASS |
| 商家编码冲突 | 独立空库中插入不同名称的 `SHOPPILOT_DEMO` 后 seed 被拒绝，未创建 demo 用户/商品/预留 | PASS |
| 用户名冲突 | 独立空库中在另一商家下插入 `demo` 后 seed 被拒绝，未创建 `SHOPPILOT_DEMO` | PASS |
| 正式商家数据不受影响 | 合成普通商家初始化前 2 商品 / 2 订单 / 1 会话 / 1 执行，seed 后完全不变 | PASS |
| CLI 非交互保护 | 管道 stdin 运行 `com.shoppilot.demo.DemoSeed seed`，`System.console()==null`，退出码 1，未写库 | PASS |

说明：第二次 seed 只返回原身份，不修复、不刷新已有数据集；本轮已实测日期和计数不变，与文档“首次初始化幂等不代表已有数据集可自动修复”一致。

---

## 5. Redis 真实认证

使用独立 Redis 7.4.2、DB 15。演示与普通商家均通过真实 HTTP 登录，Java 在 Redis 创建真实会话；全程未输出 Token/密码。

| 验收项 | 实测 | 结果 |
| --- | --- | --- |
| Demo 正常登录 | HTTP 200，`MERCHANT_ADMIN`，merchant_id=3，`expires_in=7199`（2 小时窗口内） | PASS |
| Java 创建真实 Redis 会话 | DB 15 出现 `shop-pilot:auth:login:<64位SHA-256>`；PTTL 在 7100s–7200s；值不含原始 Token | PASS |
| 正常访问商家工作台 | `/users/me`、`/merchants/me`、商品、订单、会话、销售统计均 200 | PASS |
| 用户正常退出 | `POST /auth/logout` 200 | PASS |
| 原 Redis 会话失效 | 退出后原 Token 访问 `/users/me` → 401 `AUTH_REQUIRED`；登录键被删除 | PASS |
| 失效会话不能访问业务接口 | 401（同一过滤器覆盖 `/api/v1/*`、`/api/v2/*`） | PASS |
| 用户禁用后原会话不能继续访问 | DB 置 `DISABLED` 后 → 403 `ACCOUNT_DISABLED`；恢复 `ACTIVE` 后同 Token → 200 | PASS |
| 普通商家认证不受影响 | `synth_normal` 登录 200，商品 2 件、销售统计 200、会话 1 个 | PASS |
| 错误密码 | 401 `LOGIN_FAILED` | PASS |

---

## 6. 多租户隔离

两个隔离商家：`SHOPPILOT_DEMO`（merchant_id=3）与合成 `SYNTH_NORMAL`（merchant_id=2）。双向请求均使用真实 HTTP 与真实数据库。

| 数据类型 | Demo → 普通商家 | 普通商家 → Demo | 结果 |
| --- | --- | --- | --- |
| 商品 | 404 `RESOURCE_NOT_FOUND` | 404 | PASS |
| 订单 | 404 | 404 | PASS |
| 订单明细 | 订单详情 404（明细随详情一并拒绝） | 404 | PASS |
| 销售统计 | 只返回本商家金额，和数据库一致 | 只返回本商家金额 | PASS |
| Conversation / Message | 会话消息 404；列表仅本商家 | 404；列表仅本商家 | PASS |
| Execution | 404 | 404 | PASS |
| Tool Receipt | 执行详情 404，回执不单独暴露 | 404 | PASS |
| 知识文档 | 文档详情 404；Demo 列表 0 | Demo 无文档，普通商家列表仅 1 篇 | PASS（反向详情 N/A） |

统计口径实测：

- 默认最近 7 个上海自然日：Demo `934.89`，普通商家 `0.00`（其已付款订单在今日，未进入默认窗口），与各自数据库聚合一致。
- 显式时间窗（含今日）：Demo `16.00`，普通商家 `12.34`，分别等于各自数据库聚合，互不污染。

列表隔离：Demo 商品 36 / 订单 360 / 会话 3+测试新建，普通商家商品 2 / 订单 2 / 会话 1；知识文档 Demo 0、普通商家 1。

### 6.1 Demo 只读权限

| 写操作 | Demo 实际 | 普通商家同路径基线 | 结果 |
| --- | --- | --- | --- |
| 商品创建 / 更新 / 删除 | 403 `EXECUTION_SCOPE_DENIED` | 非 Demo 拒绝（路由不存在时为 404/405） | PASS |
| 订单取消 | 403 | 同上 | PASS |
| 支付 | 403 | 同上 | PASS |
| 退款 | 403 | 同上 | PASS |
| 用户管理 | 403 | 同上 | PASS |
| 系统管理员接口 | 403 | 同上 | PASS |
| 知识文档上传 | 403 | 同上 | PASS |
| 知识库重新索引 | 403 | 同上 | PASS |

以上均通过实际 HTTP 请求确认，不是前端按钮检查。Demo 被允许的写操作只有创建会话、V1/V2 对话与退出：`POST /api/v1/conversations` 实测 201。

---

## 7. 并发与额度控制

每个场景使用从“已 seed、零预留”模板克隆的独立数据库，场景之间不删除预留来释放额度；Java/Python 每个场景重启，Redis 只清理本轮 ephemeral grant 键。

### 7.1 每日 8 次提问（S1）

| 检查 | 实测 | 结果 |
| --- | --- | --- |
| 连续 8 次执行 | 8/8 HTTP 200；新增执行 8 行；首条执行详情 `SUCCEEDED` | PASS |
| 预留记录 | 8 行；`chat_calls` 合计 32，`tool_calls` 合计 16，`cost_fen` 合计 360 | PASS |
| 重复 `client_request_id` | 409 `EXECUTION_ALREADY_EXISTS`，预留仍为 8 行 | PASS |
| 第 9 次 | 429 `RATE_LIMITED`，预留不增加 | PASS |
| 并发超额预留 / 重复执行 / 重复扣减 / 负数额度 | 均未出现 | PASS |
| 额度耗尽后历史 | 会话消息 200（16 条），执行详情 200/`SUCCEEDED` | PASS |
| 新增执行行数 | 8 | PASS |

### 7.2 两个会话竞争最后一次额度（S2）

`demo.daily-questions=1`，两个独立登录会话同时提交：

- HTTP 结果：`200,429`（恰好一个成功、一个限流）。
- 预留：1 行 `1|4|2|45`；新增执行 1 行。
- 结果：PASS（无超额预留）。

### 7.3 每日 Chat 次数上限（S3）

`demo.daily-chats=4`、`demo.chat-limit=4`：

- 第 1 次 200；第 2 次 429 `RATE_LIMITED`。
- 预留 1 行，`chat_calls=4`、`cost_fen=45`。
- 结果：PASS。

### 7.4 每日预算上限（S4）

`demo.daily-fen=60`、`chat-fen=10`、`retrieval-fen=5`（单次预留 45 分）：

- 第 1 次 200；第 2 次 429 `RATE_LIMITED`。
- 预留 1 行、45 分。
- 结果：PASS。

### 7.5 最大并发（S5）

`demo.concurrency=2`，暂停 Mock Agent 使执行保持 RUNNING：

- 实测 2 个执行同时 RUNNING。
- 第 3 个会话提交 → 429 `RATE_LIMITED`。
- 预留 2 行 `2|8|4|90`；执行 2 行。
- 结果：PASS。

### 7.6 失败 / 取消 / 超时不返还额度（S6）

`demo.seconds=5`，通过暂停/终止 Mock Agent 制造三类异常：

| 场景 | HTTP | 执行终态 | 预留 | 结果 |
| --- | --- | --- | --- | --- |
| 超时（Agent 暂停超过 5s） | **504** | **RUNNING**（未收敛，见第 11 节） | 保留 45 分 | 额度不返还 PASS；终态 FAIL |
| 客户端取消 | 客户端主动断开 | `INTERRUPTED / AGENT_EXECUTION_FAILED` | 保留 45 分 | PASS |
| Agent 被强制终止 | 请求失败 | **RUNNING**（未收敛，见第 11 节） | 保留 45 分 | 额度不返还 PASS；终态 FAIL |

三类共 3 条预留，均未返还；`demo_reservation` 与执行行一一对应。

### 7.7 跨商家额度污染（S7）

在 Demo 当日额度已耗尽（`1|4|2|45`）的库上，普通商家执行：

- 普通商家 HTTP 200，执行 `SUCCEEDED`。
- Demo 预留仍为 `1|4|2|45`，普通商家无 `demo_reservation`。
- 结果：PASS。

### 7.8 工具调用次数上限（BLOCKED）

Java 预留正确记录 `tool_calls=2`；但 Mock Worker 不发起任何业务工具调用，无法通过真实 HTTP 触发“超过 2 次工具调用”。真实 Provider 在本轮明确禁止。

补充离线证据：`tests/test_v1_1_batch02_catalog_tools.py -k demo_tool_limit` 使用 Fake Worker 验证“超限前阻断派发”，`1 passed`。该结果不能替代真实链路验收，因此本项标记 **BLOCKED**，未标记 PASS。

---

## 8. Java / Python 服务重启

使用独立库 `shop_pilot_qrestart`，Mock Agent：

| 检查项 | 实测 | 结果 |
| --- | --- | --- |
| 重启前执行 | 2 次均 200 | PASS |
| 重启前预留 | `2|8|4|90` | PASS |
| 重启 Java + Python | 均健康启动 | PASS |
| 原 Redis 会话 | 重启后原 Token `/users/me` → 200/demo | PASS |
| 历史执行 | 执行详情 200/`SUCCEEDED` | PASS |
| 重复请求保护 | 重启后复用原 `client_request_id` → 409 `EXECUTION_ALREADY_EXISTS` | PASS |
| 预算是否被重置 | 否，重启后仍 `2|8|4|90` | PASS |
| 重启后再执行 6 次 | 6/6 HTTP 200 | PASS |
| 累计 | `8|32|16|360` | PASS |
| 第 9 次 | 429 `RATE_LIMITED` | PASS |

注意：该场景曾在重启后首次执行时受跨场景 Redis grant 键复用影响，出现 `AUTH_STATE_UNAVAILABLE`；清理本轮自有 ephemeral grant 键后复跑全部通过。该现象是测试隔离脚本问题，不是生产逻辑问题。

---

## 9. Provider 调用统计

| 项目 | 实测 |
| --- | --- |
| Python Worker | `J01_WORKER_MODE=mock` |
| 语义模式 | `rules` / `legacy` |
| 真实 LLM Key | 未配置（进程环境无 `LLM_API_KEY` / Qwen / DeepSeek 变量） |
| Java → Python | 仅 `http://127.0.0.1:18000` |
| Python → Java | 仅 `http://127.0.0.1:18080` |
| 日志中模型厂商域名 | 0 命中（`api.deepseek.com`、`qianwenaiapi`、`dashscope`、`openai.com`） |
| 模型调用标记 | 0 命中 |
| 非回环 TCP 连接 | 0 |
| 真实模型 API 调用次数 | **0** |
| Embedding / Rerank 调用 | **0** |

Mock 回答为确定性文本，不查询真实经营数据；本报告不对真实模型语义质量作结论。

---

## 10. 测试环境清理

| 项目 | 实测 |
| --- | --- |
| 停止 Java / Python | 已停止，18080 / 18000 无监听 |
| 停止 Redis | 已停止，36379 无监听 |
| 停止 MySQL | 已停止，33306 无监听 |
| 删除临时 MySQL datadir / Redis 数据目录 | 已删除 |
| 删除本轮临时 MySQL/Redis 二进制与下载包 | 已删除 |
| 删除测试密码、内部服务密钥、Redis/MySQL 临时凭据 | 已删除（运行期仅 DPAPI 临时保存） |
| 保留证据 | 保留 `runtime-data/acceptance-01/evidence/`（日志、JSON、数据库审计输出）与测试脚本 |
| 其他项目 Redis / MySQL 数据 | 未触碰 |
| 生产 Redis DB 14 / 生产 MySQL | 未连接、未修改 |
| 真实商家数据 | 未使用，全部为合成数据 |
| Git 修改 | 仅新增本报告；无 commit/push/merge/tag |

---

## 11. 未解决问题与结论

### 11.1 执行终态缺陷（OPEN，建议优先修复）

**现象**：当上游 Agent 在 SSE 响应头到达前超时或进程被强制终止时，HTTP 返回 504/失败，`demo_reservation` 正确保留（不返还额度），但 `agent_execution` 行长期保持 `RUNNING`，`finished_at=NULL`、`error_code=NULL`。

**复现证据**（`runtime-data/acceptance-01/evidence/defect-stuck-running.txt`）：

| execution_id | 场景 | HTTP | 执行终态 | 预留 |
| --- | --- | --- | --- | --- |
| 8 | `demo.seconds=5` + Agent 暂停 | 504 | `RUNNING`（≥2 分钟，清理前多次查询仍未收敛） | 4 chat / 2 tool / 45 分 |
| 9 | 客户端取消 | 客户端断开 | `INTERRUPTED / AGENT_EXECUTION_FAILED` | 4 / 2 / 45 |
| 10 | Agent 被强制终止 | 请求失败 | `RUNNING`（≥2 分钟，清理前多次查询仍未收敛） | 4 / 2 / 45 |

**影响**：

- `demo.concurrency` 按数据库中 `status='RUNNING'` 计数；泄漏的 RUNNING 行会占用并发名额，直到 Java 进程重启或人工恢复。
- 执行详情长期显示 RUNNING，与客户端已收到 504 的事实不一致。
- 每日额度不会因此返还（符合设计），但并发可用性会下降。

**建议方向（本轮未改代码，等待授权）**：

1. 在 `AgentStreamClient` 的 `HeaderTimeout` / 连接失败路径上，确保有限事务内把执行收敛到 `INTERRUPTED/AGENT_TIMEOUT` 或 `FAILED`，并释放 Runtime 保护登记。
2. 或在 Runtime 监督线程增加“数据库 deadline 过期扫描”，对清理未确认的执行执行终态收敛；不能只依赖进程重启恢复。
3. 修复后重跑 S5/S6，确认并发名额释放、预留仍不返还。

**严重度判断**：中高。它不造成超额预留或退款，但会造成并发名额泄漏；因此本轮不能判定为完整 PASS。

### 11.2 BLOCKED 项

| 项目 | 原因 | 本轮证据 |
| --- | --- | --- |
| 工具调用次数上限（真实 HTTP 超限） | Mock Worker 零工具调用；真实 Provider 禁止 | Java 预留 `tool_calls=2` 正确；离线 Fake Worker 测试 1 passed |
| 6 篇知识文档实际入库 / 索引 | 需要 Qdrant + Embedding（千问）真实出站，未获授权 | 源码定义 6 篇；数据库 0 篇；未调用 Embedding/Qdrant |
| 真实模型语义质量 | 明确禁止真实 Qwen/DeepSeek | 0 次调用 |

### 11.3 其他观察

- Windows MySQL 时区表需人工修正固定偏移，见第 2 节；这是环境准备限制，不是代码缺陷。
- 测试脚本曾因跨场景复用 execution id 与 Redis grant 键冲突出现一次 `AUTH_STATE_UNAVAILABLE`；清理本轮自有 ephemeral 键后复跑通过，属于测试隔离脚本问题。
- 知识文档反向详情（普通商家访问 Demo 文档）无法测试，因为 Demo 无 READY 文档且禁止伪造 READY 状态；列表隔离已通过。

### 11.4 最终结论

```text
PHASE12_LITE_ISOLATED_DATABASE_ACCEPTANCE = NOT_PASS
```

未通过原因不是迁移、认证、隔离或额度主链路失败，而是：

1. 发现并复现 1 项执行终态不收敛缺陷（第 11.1 节）；
2. 工具调用上限、知识文档索引入库与真实模型语义 3 项因授权/Provider 限制标记 BLOCKED。

在负责人确认缺陷处理方案并授权上述 BLOCKED 项后，可重新执行 S5/S6 与索引验收，再申请 PASS。

---

## 12. 下一步建议

1. **优先评审 11.1**：确认“上游超时/崩溃时执行行保持 RUNNING”是否属于必须修复的缺陷；若确认，先修复并用本轮 S5/S6 脚本回归。
2. **工具上限专项**：在独立授权下使用受控 Fake Tool Worker 或限定真实 Provider 预算，验证第 3 次工具调用在派发前被阻断。
3. **知识索引专项**：获授权后使用隔离 Qdrant + 受控 Embedding，执行 `DemoSeed index`，核对 6 篇 READY、引用与拒答；本轮不得伪造 READY。
4. **保留证据**：`runtime-data/acceptance-01/evidence/` 内含各阶段控制台输出、JSON 断言、迁移/审计 SQL 结果和缺陷证据，供复核。
5. **不要清理生产共享存储**：本轮所有清理均限于新建临时实例，未触碰既有认证测试数据与生产 Redis/MySQL。

---

## 附录 A · 关键证据文件

| 文件 | 内容 |
| --- | --- |
| `runtime-data/acceptance-01/evidence/environment-summary.txt` | Git、JDK、Maven、Python、MySQL、Redis 版本与端口 |
| `runtime-data/acceptance-01/evidence/final-audit.txt` | 表数量、FK/CHECK、Demo/普通商家计数、孤儿检查、UTC、订单日期窗口 |
| `runtime-data/acceptance-01/evidence/seed-first.txt` / `seed-second.txt` | 首次/第二次 DemoSeed 输出与计数 |
| `runtime-data/acceptance-01/evidence/seed-wrong.txt` | 错误密码拒绝 |
| `runtime-data/acceptance-01/evidence/seed-conflict.json` | 商家编码/用户名冲突、CLI 非交互、哈希格式 |
| `runtime-data/acceptance-01/evidence/phase-auth.json` / `.out.txt` | Redis 认证全量断言 |
| `runtime-data/acceptance-01/evidence/phase-isolation.json` / `.out.txt` | 双向隔离、只读权限、统计口径 |
| `runtime-data/acceptance-01/evidence/quota-s1..s7.json`、`quota-r.json` | 额度、并发、异常不返还、重启不重置 |
| `runtime-data/acceptance-01/evidence/defect-stuck-running.txt` | 执行终态缺陷数据库证据 |
| `runtime-data/acceptance-01/evidence/python-tool-limit-unit.txt` | 工具上限离线 Fake Worker 补充证据 |
| `runtime-data/acceptance-01/evidence/mysql-error.log` / `redis-server.log` | 临时实例日志（清理前归档） |

## 附录 B · 复现入口

测试脚本保留在 `runtime-data/acceptance-01/`（被 Git 忽略）：

- `phase-auth.ps1`：Redis 认证。
- `phase-isolation.ps1`：多租户与只读权限。
- `quota.ps1 -Scenario s1..s7|r`：额度、并发、异常、重启。
- `phase-seed-conflict.ps1`：DemoSeed 冲突与 CLI 保护。
- `harness/com/shoppilot/demo/AcceptanceHarness.java`：测试专用 seed 驱动（不属于业务代码）。

复跑前需重新准备独立 MySQL 8.0.46、Redis 7.4.2、随机密码与内部服务密钥，禁止直接复用本报告已清理的实例。
