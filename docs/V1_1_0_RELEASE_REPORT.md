# ShopPilot AI V1.1.0 发布记录

2026-12-12（Asia/Shanghai）。`V1_1_0_RELEASE = PARTIAL`，`PRODUCTION_CHANGED = TRUE`。原定 V1.1.0 SHA 正在公网运行。双角色页面隔离、零模型路径和 P1、P2、P3、P5 通过。P4 错误拒答，执行详情缺少工具名称。负责人选择保留原定 SHA。

## 接管与工程证据

- 本地 `main` 接管时干净，较实际 GitHub `main` 领先四次提交。V1 基线为 `5fbc533455b1e5b6ae5544ac0415839fd99ef9f9`，候选目标为 `7692affb529238e6002e3465c8d82d6f2f565eda`。GitHub 普通快进成功，远端实际引用已回读确认。
- 代码备份 `D:\Project\shop-pilot-ai-backups\shoppilot-v1.1.0-pre-release.bundle` 为 4,275,380 字节，SHA-256 为 `068ca3f820cc4f8b9ade903f58394f63b1ac270f028b115745cebd4108d8ff4b`。`git bundle verify` 通过，包含 `main` 和旧 `v0.1.0` 可达历史。检查范围包含敏感路径、常见凭据格式和本机已知配置值，命中项经核对属于测试夹具。
- Gemini 报告 Python 5,107、Java 2,491、前端 12 项通过以及 TypeScript 与 Vite 构建通过。接管核对了最新 Java Surefire 批次共 2,491 项，0 失败、错误或跳过，并在 OCI 重新构建 Java 和前端候选制品。历史全量测试和真实模型实验本轮未重跑。
- 业务报告 `deepseek-report-688f9953.json` 与账本逐条对应 30 次 DeepSeek 请求。A1–A7 成功，A8 为预期缺参，报告内 SSE 与数据库的执行编号和终态一致。RAG 报告 `deepseek-rag-report-227a5e32.json` 对应 5 次 DeepSeek 请求，R1/R3 有来源，R2 无来源并拒答。两次隔离验收均记录 15 表、Redis DB 15 清零，账本保持原样。历史 RAG 使用 Fake Embedding。

## 现网备份与 ARM64 制品

| 项目 | 核验结果 |
| --- | --- |
| V1 现网运行 JAR | `b228bdb5cefd1d534b5372cd4dbcce11824d7ff9047668f659e1e8dfe2bb2f13`，与 V1 归档一致 |
| 生产备份 | `/var/backups/shoppilot-release-gate/v1.1.0-pre-20261212T094103Z-7d57eb5c/v1-before-v1.1.0.tar.gz.gpg`，75,618,399 字节 |
| 加密归档 SHA-256 | `34c75ce02bd615212a98292cd17eb15366e36cc1cd5f841d3565053691723d76` |
| 一致性边界 | Native 停新请求，旧 Nginx Worker 退出，RUNNING Execution、PENDING 回执、PROCESSING 知识任务均归零 |
| MySQL | `binlog.000003:142334`。隔离 MySQL 恢复验证 15 表计数一致。商家 1、账号 2、会话 2、执行 2、消息 3、知识文档 1，商品、订单、回执均为 0 |
| Qdrant / 知识原件 | 正式集合 1 Point，快照校验和经下载复核并检查归档结构。原件 1 份并保留哈希 |
| Redis | DB 14 为 0 键，AOF 开启，AOF 写入与 RDB 状态均为 `ok` |
| V1 / Docker 回滚资产 | `limited-v1-final-e9ca1ae33c88` 的两个加密包与旧清单哈希一致 |
| V1.1.0 Java JAR | `03297331718f56f2843fbea8a20608120a919342dffdd49bc9fb13dc06688449`，OCI JDK 17 构建成功 |
| V1.1.0 Python | ARM64 Python 3.11.13，候选依赖清单与 V1 相同，经服务账号导入验证。源码清单 SHA-256 `8a2439371fa881309d48820b7579c6f602d43226e67553fa3f52eb03ab161377` |
| V1.1.0 Frontend | OCI 的 `npm ci --offline` 与 `npm run build` 通过。文件清单 SHA-256 `1d04353e42f047bf664e8d25f1f480a3f4c69f79439978c9e18b34b0e5fba6b2` |
| 接管时资源 | 4 CPU，24 GB 内存、约 21 GB 可用，根分区 193 GB、约 180 GB 可用 |

首次切换中，全站维护规则将 Nginx 自身的健康探针变为 503，引发前端启动失败。Java/Python 已验证应用层恢复并保全备份。修正为只暂停 Native 业务 API，保留 `/healthz`，并以 binlog 与 15 表计数核对备份边界后继续。

重试通过。新 Java 与旧 Python 在目录工具关闭时启动成功；双端新版健康后再依次开放目录工具和快速路径。新 Python 的实际进程已加载 DeepSeek、`deepseek-flash`、Thinking 关闭，生产存储配置、内部认证与千问 Embedding 凭据逐项比对一致。Qdrant 集合为 green，稠密向量为 1024 维。新版前端由 Native Nginx 提供，现网 `/opt/shoppilot` 主仓库保持 V1 供回滚，运行制品直接来自准确的 V1.1.0 候选目录。

## 公网验收门禁

切换后首页、新版静态资源与 `/healthz` 均为 200，匿名访问会话 API 为 401。商家管理员可进入经营工作台、商品和订单页，并被拒绝进入平台管理入口。系统管理员实际显示 `SYSTEM_ADMIN` 且未绑定商家，访问商品管理回到平台入口。会话中 V1 执行 9 的详情可读，刷新后原会话及新版回复均可读。

| 场景 | 公网与持久化核验 | Chat / Embedding | 执行耗时 |
| --- | --- | ---: | ---: |
| 简单问候 | 成功，执行 11 | 0 / 0 | 295 ms |
| 能力介绍 | 成功，执行 12 | 0 / 0 | 80 ms |
| P1 商品 | 正式库无商品，正确返回空列表。执行 13，`list_products` 回执成功 | 4 / 0 | 2,547 ms |
| P2 订单 | 正式库无订单，正确返回空列表。执行 14，`list_orders` 回执成功 | 4 / 0 | 3,147 ms |
| P3 销售 | 上海昨日自然日 `PAID_AT_GROSS` 口径，销售额 0.00 CNY、支付 0 笔，经独立 SQL 核对。执行 15 | 4 / 0 | 3,369 ms |
| P4 知识 | **未通过**。正式知识库已有适用的退货规则，页面拒答且持久化来源为 0。执行 16 | 1 / 1 | 2,567 ms |
| P5 缺参 | `MISSING_BUSINESS_PARAM`，页面提示补充商品编号或 SKU，无工具回执。执行 17 | 2 / 0 | 1,838 ms |

公网验收消耗 15 次 DeepSeek Chat、1 次千问 Embedding、0 次 Qwen Chat、0 次重排、0 次自动重试。16 次 Provider HTTP 均为 200。五次执行均持久化 `deepseek/deepseek-flash`，共 18,949 输入 Token、895 输出 Token。预算守卫按场景在 HTTP 派发前计数，失败与超时也计入额度。七次公网聊天响应均为 HTTP 200，终态与持久化一致。P1–P5 在同一授权商家下核对执行、消息、回执与数据归属，所观察路径未发现跨商家数据、越权工具、虚构业务数据或虚构来源。

验收启动器已撤除，Python 正常入口为 `app.main:app`。账本保留于 OCI `/var/lib/shoppilot-v11-acceptance/ledger/calls.sqlite`，SHA-256 为 `def03e3249690fabc6348d268a96a797cae1552ede568a6934f654b90448c11f`。再次核对六服务全部 active，Native Nginx 配置通过检查，首页与健康端点 200、匿名会话访问 401，在途执行、待处理回执和处理中知识任务均为 0。Native 访问日志不含时间戳，可见 5 次 503，无法从该日志逐条区分维护窗口。最终主机负载 0.10 / 0.15 / 0.18，约 21 GB 可用内存、180 GB 可用磁盘。

## 公网缺口与发布判定

P4 的正式原件与数据库 SHA-256 一致，同租户的 Qdrant 片段通过应用来源签名验证。离线对照中，原问题筛出 0 条引文，仅去掉“本店”的同主题问法筛出 1 条。V1 与 V1.1 的检索和引文筛选模块内容一致。此缺口发生在现有字面筛选，拒答时没有伪造来源。离线定位消耗 0 次 Provider 请求。

前端执行详情依赖公开状态返回的 `tool_names`。从公网读取执行 13 的详情及查询状态，界面缺少“调用工具”，而生产工具回执已记录 `list_products`。Java 的 `ExecutionView` 当前没有该字段。该缺口影响诊断展示，商品与订单查询、销售、知识拒答和缺参提示的实际行为已验证。负责人选择保留原计划和原 SHA。本轮未修改业务代码，未创建或推送 `v1.0.0` / `v1.1.0`。

运行制品与 GitHub `main` 对应 `7692affb529238e6002e3465c8d82d6f2f565eda`。OCI `/opt/shoppilot` 保持 V1 源码和原制品入口供已验证回滚使用，现网候选目录是独立的 V1.1.0 检出。恢复操作先排空、关闭 Catalog Grant，随后恢复原 Python 和加密归档内的 Qwen 配置，再恢复 Java JAR 和前端入口。单次回滚保全所有新历史记录。 [增量发布 Runbook](V1_1_INCREMENTAL_RELEASE_RUNBOOK.md)

---

## V1.1.0 Repair 生产部署与最终公网验收（2026-12-12）

本轮已按负责人授权完成 Git 收口、GitHub 推送、OCI Osaka 原生生产备份与部署、公网基础探活、双角色公网登录验证、真实 DeepSeek Agent 验收（A1–A3）、真实 RAG 验收（R1–R3）及最终生产健康检查。

最终门禁状态汇总：
- `GITHUB_MAIN = SYNCED`（代码提交 `137b09ed4253a26de1eb342ece68d188113242db`，随后另作文档收口提交）
- `V1_1_0_REPAIR = DEPLOYED`（OCI 现网运行 `/opt/shoppilot-v11-137b09e/repo`）
- `PUBLIC_SMOKE = PASS`
- `DUAL_ROLE_ACCEPTANCE = PASS`（注：含下文记录的浏览器沙盒 `localStorage` 边界说明）
- `AGENT_LIVE_ACCEPTANCE = PASS`（A1 `#18`、A2 `#19`、A3 `#21` 全部成功；另记录 `#20` 非常规问法路由边界）
- **`RAG_LIVE_ACCEPTANCE = PARTIAL`**（R1 `#22` 与 R3 `#24` 通过；R2 `#23` 因生产 Markdown 标题后空行/CRLF 未匹配 `_RETURN_POLICY` 正则而拒答，根因已离线复现；因千问 Embedding 已达 `3/3` 硬上限，严守预算未补测）
- `PROVIDER_BUDGET = WITHIN_LIMIT`（DeepSeek Chat `17/24`、Qwen Embedding `3/3`、Qwen Chat `0/0`、Reranker `0/0`、自动重试 `0/0`）
- `ROLLBACK_ASSETS = PRESERVED`

### 1. Git 与 GitHub 同步

- 基线提交：`7692affb529238e6002e3465c8d82d6f2f565eda`
- 文档归档提交：`1667581`（`docs(release): archive V1.1.0 initial release report and handoff baseline`）
- 修复部署提交：**`137b09ed4253a26de1eb342ece68d188113242db`**（`fix(v1.1.0): improve RAG grounding and execution tool details`）
- 推送结果：普通快进推送至 GitHub `origin/main` 成功，未执行 Force Push，暂未创建正式版本 Tag。

### 2. OCI Osaka 备份、原生构建与服务切换

| 项目 | 核验结果 |
| --- | --- |
| 部署前完整备份 | `/var/backups/shoppilot-release-gate/v1.1.0-repair-pre-20261212T110431Z` |
| MySQL 备份 | `shop_pilot_v1_release.sql.gz`（15 张表、`gzip -t` 通过，SHA-256 `8bd8d4287b66cac4ec91aa6ed38424d2aabd767d9259f58de56ce1c53d89ecb5`） |
| 旧运行 JAR 备份 | `backend-java-7692aff.jar`（SHA-256 `03297331718f56f2843fbea8a20608120a919342dffdd49bc9fb13dc06688449`） |
| 前端 dist 备份 | `frontend-dist-7692aff.tar.gz`（`tar -tzf` 通过，SHA-256 `3fe325de3ef59eced2cd971df54cb5f784bb748330170fdfe54ba9938b9230a2`） |
| Systemd / Nginx 备份 | `systemd-and-nginx-configs.tar.gz`（`tar -tzf` 通过，SHA-256 `c4cffae237c08f7b8cd62beb34ff8d8c0e5464beaa190a1db124d89b84ccd624`） |
| 新候选目录 | `/opt/shoppilot-v11-137b09e/repo`（`137b09ed4253a26de1eb342ece68d188113242db`，`FRONTEND_CHANGED=0`、`PYDEPS_CHANGED=0`、`SQL_CHANGED=0`） |
| 新 Java ARM64 JAR | SHA-256 `eea810cab99bd343ef66ca496edd142e31ff671ce8f96c9dae1bae1716a368b0`（OCI JDK 17.0.21.1 / Maven 3.9.15 离线构建通过） |
| 新 Python 入口 | `/opt/shoppilot-v11-137b09e/repo/agent-python`（`answering.py` SHA-256 `9013c040f5b64574905300fd0535b0aa532f5421aeeb9842e465465005aa3cf0`，`shoppilot-agent` 导入校验通过） |
| 生产环境文件 | `/etc/shoppilot/shoppilot-native.env`（`d6d798...0418`）与 `/etc/shoppilot/shoppilot-release-v1.env`（`2eb12b...0c0`）哈希均未变更 |
| 回滚资产 | `/opt/shoppilot`（V1 `5fbc533`）、`/opt/shoppilot-v11-7692aff/repo`（原 V1.1.0 `7692aff`）、历史备份与全部 Docker 容器/数据卷完整保留 |

### 3. 公网基础探活、双角色验收与 Execution Detail

- **公网基础探活（PASS）**：`https://shop.wgqiang.com/` 200、`/assets/index-8bJly-rF.js` 200、`/assets/index-Dsfoxcnk.css` 200、`/healthz` 200 (`ok`)；未登录访问 `/api/v1/conversations`、`/api/v1/products`、`/api/v1/orders`、`/api/v1/agent-executions/13` 及 `POST /api/v1/chat/stream` 均返回 `401 AUTH_REQUIRED`。
- **商家管理员 `qiang`（负责人浏览器亲自登录，完成后正式界面退出）**：
  - 5 个页面 `/overview`、`/products`、`/orders`、`/assistant`、`/knowledge` 全部正常加载、零控制台报错；访问 `/admin` 自动重定向回 `/overview`。
  - 6 个业务接口均返回 `HTTP 200`：`/api/v1/users/me`（`id=1`、`merchant_id=1`、`MERCHANT_ADMIN`、`ACTIVE`）、`/api/v1/merchants/me`（`qiang-shop`）、`/api/v1/products`（0 条）、`/api/v1/orders`（0 条）、`/api/v1/conversations`（2 个历史会话）、`/api/v1/knowledge/documents`（1 份 `READY` 文档）。
  - **Execution Detail 公网验收（历史会话 8）**：
    - Execution `11`：`SUCCEEDED`，`tool_names: []`，前端无 `调用工具` 区，显示 `0（快速响应）`。
    - Execution `13`：`SUCCEEDED`，`tool_names: ["list_products"]`，前端 `执行详情` 显示 `调用工具：商品列表查询`。
    - Execution `14`：`SUCCEEDED`，`tool_names: ["list_orders"]`，前端 `执行详情` 显示 `调用工具：订单列表查询`。
    - Execution `15`：`SUCCEEDED`，`tool_names: ["get_sales_summary"]`，前端 `执行详情` 显示 `调用工具：销售额与付款订单统计`。
- **系统管理员 `shop-root`（负责人浏览器亲自登录，完成后正式界面退出）**：
  - `/admin` 正常加载，页面展示 `SYSTEM_ADMIN 已认证`、`登录用户名：shop-root`、`所属商户：NULL（无商户归属）`。
  - 访问 `/overview`、`/products`、`/orders`、`/assistant`、`/knowledge` 全部自动重定向回 `/admin`。
  - `GET /api/v1/users/me` 返回 `HTTP 200`，`role: "SYSTEM_ADMIN"`、`merchant_id: null`。
  - **边界说明**：因 SPA 路由守卫未挂载商户页且内置浏览器沙盒禁止脚本读取 `localStorage` Bearer 令牌，未能从浏览器内以 `shop-root` 令牌直接主动请求未挂载的 6 个商户 API；已核实全部后端商户 Controller（`MerchantController`、`ProductController`、`OrderController`、`ConversationController`、`KnowledgeDocumentController`、`AgentExecutionStatusController`）均经 `LoginPrincipal.requireMerchantId()` 强校验并由自动化测试覆盖。

### 4. 真实 DeepSeek Agent 与真实 RAG 公网验收（新会话 `conversation_id=9`）

运行前从 `shoppilot-agent.service` 进程环境变量确认：`LLM_PROVIDER=deepseek`、`LLM_BASE_URL=https://api.deepseek.com`、`LLM_MODEL=deepseek-flash`、`LLM_ENABLE_THINKING=false`、`LLM_API_KEY` 与千问 `KNOWLEDGE_EMBEDDING_API_KEY` 均已配置、`KNOWLEDGE_RERANK_ENABLED=false`、`KNOWLEDGE_HYBRID_ENABLED=false`、`QwenProvider` 强制 `max_retries=0`。

| 编号 | 提问 | Execution ID | 状态 | DeepSeek Chat | Qwen Embedding | 工具回执 / `tool_names` | 输入 / 输出 Token | 耗时 | 验收结论 |
| --- | --- | ---: | --- | ---: | ---: | --- | ---: | ---: | --- |
| A1 | `昨天卖了多少钱？` | 18 | `SUCCEEDED` | 4 | 0 | `get_sales_summary` (`SUCCEEDED`) / `["get_sales_summary"]` | 11,972 / 500 | 4,271 ms | **PASS**（前端显示 `销售额与付款订单统计`，返回 0.00 CNY / 0 笔） |
| A2 | `我的店铺现在有什么商品？` | 19 | `SUCCEEDED` | 4 | 0 | `list_products` (`SUCCEEDED`) / `["list_products"]` | 2,528 / 128 | 2,978 ms | **PASS**（前端显示 `商品列表查询`，返回空列表） |
| A3-尝试1 | `看看我店铺的订单` | 20 | `FAILED` (`MODEL_CALL_FAILED`) | 1 | 0 | 无 / `[]` | 5,329 / 146 | 851 ms | 非常规问法未命中 `_ORDER_CATALOG_SIGNAL`，回落旧销售规划器失败（未重试） |
| A3 | `查看订单列表` | 21 | `SUCCEEDED` | 4 | 0 | `list_orders` (`SUCCEEDED`) / `["list_orders"]` | 2,567 / 129 | 2,374 ms | **PASS**（前端显示 `订单列表查询`，返回空列表） |
| R1 | `知识库：退货规则是什么？` | 22 | `SUCCEEDED` | 2 | 1 | 无 P02 回执 / `[]` | 510 / 49 | 2,349 ms | **PASS**（1 条核验来源 `c0164f11...md`，原文与定制商品例外完整持久化） |
| R2 | `知识库：本店退货规则是什么？` | 23 | `SUCCEEDED` | 1 | 1 | 无 P02 回执 / `[]` | 330 / 45 | 1,460 ms | **FAIL（误拒答，0 来源）**，详见下方根因定位 |
| R3 | `知识库：本店会员积分怎么兑换？` | 24 | `SUCCEEDED` | 1 | 1 | 无 P02 回执 / `[]` | 331 / 46 | 2,362 ms | **PASS**（明确拒答，`sources: []`，零虚构引用） |

### 5. Provider 预算与 Token 统计

| Provider | 实际调用次数 | 预算硬上限 | 状态 |
| --- | ---: | ---: | --- |
| DeepSeek Chat (`deepseek-flash`) | 17 | 24 | `WITHIN_LIMIT` |
| Qwen Embedding (`text-embedding-v4`) | 3 | 3 | `WITHIN_LIMIT`（已达硬上限，严守停止策略） |
| Qwen Chat | 0 | 0 | `WITHIN_LIMIT` |
| Reranker | 0 | 0 | `WITHIN_LIMIT` |
| 自动重试 | 0 | 0 | `WITHIN_LIMIT` |

- **本轮累计 Token（MySQL `agent_execution` ID 18–24 精确汇总）**：输入 `23,567` Token、输出 `1,043` Token（另含 3 条中文短查询 Embedding）；按 `deepseek-flash` 与 `text-embedding-v4` 公开单价估算总费用约 **¥0.03–¥0.06 CNY**（最终账单以厂商控制台为准）。

### 6. 最终生产健康检查（第六阶段：PASS）

- **六项 Native 服务**：`mysql.service`、`redis-server.service`、`shoppilot-qdrant.service`、`shoppilot-agent.service`、`shoppilot-backend.service`、`shoppilot-frontend.service` 全部 `active`。
- **数据与隔离边界**：
  - MySQL `shop_pilot_v1_release`：`RUNNING` 执行 = 0、`PENDING` 回执 = 0、`PROCESSING` 文档 = 0。
  - Redis：DB 14 = 3 键，DB 0 = 0 键，DB 15 = 0 键。
  - Qdrant：`shoppilot_knowledge_release_v1` `green` 1 Point；历史集合 `shoppilot_knowledge_hybrid_v1` `green` 2 Points 未改动。
  - 知识文件目录 `/var/lib/shoppilot/knowledge-release-v1` 未变更（仍为原 197 字节文件 `66d89b7488c14780bc5734cb16dd7cf1.md`）。
- **防火墙、回滚资产与公网探活**：UFW 保持 `active` 且规则未变更（`22/tcp` 与 `10.66.0.2 80/tcp on wg0 from 10.66.0.1`）；全部既有 Docker 容器与数据卷及历史备份完整保留；最终公网 `GET /` = 200、`GET /healthz` = 200、未登录 `GET /api/v1/conversations` = 401。

### 7. 剩余问题与待负责人确认项（已于收尾补丁关闭前两项）

1. **R2（`知识库：本店退货规则是什么？`，Execution 23）现网误拒答** → **已于下节收尾补丁 `5a6d480` 修复并通过公网复验（Execution 25 PASS）**。
2. **非标准订单查询口语覆盖缺口（Execution 20）** → **已于下节收尾补丁 `5a6d480` 补齐并通过本地 + OCI 零付费路由复验**。
3. **`shop-root` 6 个未挂载商户 API 的公网实发校验**：因前端路由拦截 + 浏览器沙盒令牌隔离限制未在公网直接发起；后端已确认全覆盖 `LoginPrincipal.requireMerchantId()`。
4. 正式版本 Tag（`v1.0.0` / `v1.1.0`）、Phase 10 生产启用（`NOT_READY`）与 Phase 11 Stage 3 真实 Qwen 验收（`OPEN`）继续等待负责人独立决策。

---

## V1.1.0 最终收尾补丁与公网闭环复验（2026-12-12）

本轮针对上述两个实测遗留问题实施定向修复、Python 专项回归、OCI Osaka 仅更新 Python Agent 与单次公网 RAG 复验，全部门禁通过：

- `RAG_MARKDOWN_FIX = PASS`
- `ORDER_ROUTING_FIX = PASS`
- `TARGETED_TESTS = PASS`
- `GITHUB_MAIN = SYNCED`
- `OCI_NATIVE = HEALTHY`
- `PUBLIC_RAG_RETEST = PASS`
- `ROLLBACK_ASSETS = PRESERVED`

### 1. 定向修复、测试与 GitHub 同步

- **修复提交**：**`5a6d4802ff0b14b3573aeb8ae1a807a8ba103216`**（`fix(v1.1.0): handle markdown blank-line/CRLF in RAG grounding and colloquial order queries`），已普通快进推送至 GitHub `origin/main`（无 Force Push、暂未创建正式 Tag）。
- **Bug 1（RAG Markdown 换行兼容）**：更新 `agent-python/app/knowledge/answering.py` 的 `_RETURN_POLICY`，兼容 LF、CRLF 与标题后一个或多个空行，原样返回原文证据、不降低证据门禁、不影响 P05/Finish/租户隔离；在 `test_knowledge_answering.py` 新增 LF 单换行、LF 双换行、CRLF 双换行、多空行及无关/插段拒答测试。
- **Bug 2（订单口语路由）**：更新 `agent-python/app/semantics/catalog_router.py` 的 `_ORDER_CATALOG_SIGNAL`，覆盖“看看我店铺的订单”“我店铺的订单”“本店订单”“我的订单”“帮我看看订单”等表达，保持商品查询、销售统计、退款与知识库不被劫持；在 `test_v1_1_batch02_catalog_tools.py` 新增正/负向路由与端到端 `list_orders` 确定性测试。
- **定向回归结果（0 真实 Provider 调用）**：`test_knowledge_answering.py`、`test_knowledge_retrieval.py`、`test_v1_1_batch02_catalog_tools.py`、`test_v1_1_provider_adapter_and_catalog_repair.py`、`test_v1_1_fast_path_and_errors.py`、`test_j01.py` 共 **191/191 通过**（3.05s），`git diff --check` 通过。

### 2. OCI Osaka 仅更新 Python Agent 与零付费实机复验

- **更新前备份**：`/var/backups/shoppilot-release-gate/v1.1.0-py-patch-pre-20261212T114346Z`（切流前核对 RUNNING=0、PENDING=0、PROCESSING=0；备份 `agent-python-app-137b09e.tar.gz` 与旧 drop-in）。
- **新候选目录**：`/opt/shoppilot-v11-5a6d480/repo`（`5a6d4802ff0b14b3573aeb8ae1a807a8ba103216`，复用现有 ARM64 Python 3.11.13 `.venv`）；`answering.py` SHA-256 `5b4fc307...815acf3`，`catalog_router.py` SHA-256 `3aa358ff...797c79a8e`。
- **零付费实机预检**：以 `shoppilot-agent` 账号读取现网 197 字节 CRLF 原件（`/var/lib/shoppilot/knowledge-release-v1/66d89b7488c14780bc5734cb16dd7cf1.md`）验证 `OCI_PROD_FILE_RAG_CHECK=PASS`；订单口语正/负向路由验证 `OCI_ZERO_COST_ORDER_ROUTING_CHECK=PASS`（0 模型消耗）。
- **服务与隔离**：仅将 `shoppilot-agent.service.d/96-v1.1.0-artifact.conf` 切换至 `/opt/shoppilot-v11-5a6d480/repo/agent-python` 并重启；Java Backend 维持 `137b09e` JAR、Frontend 维持 `7692aff` `dist`、`/etc/shoppilot/*.env` 哈希未变。六项 Native 服务全部 `active`，保留 `/opt/shoppilot`（V1）、`/opt/shoppilot-v11-7692aff/repo`、`/opt/shoppilot-v11-137b09e/repo` 与全部 Docker 资产（8 容器 / 9 数据卷）。

### 3. 公网单次 RAG 复验（Execution 25，PASS）

- **提问**：`知识库：本店退货规则是什么？`（`qiang` 正式登录 `https://shop.wgqiang.com/assistant` 会话 9，单次发送，完成后正式退出登录）。
- **结果**：`execution_id=25`，`status=SUCCEEDED`，耗时 `3,343 ms`，`tool_names=[]`，输入 `527` Token、输出 `62` Token。
- **引用与持久化**：前端展示 `参考来源: c0164f11eb264ac7a67924cf83716d72.md`（1 条），原文完整包含七天退货规则与定制商品例外条款；MySQL `chat_message`（`id=47`）持久化来源 `[{"page": null, "heading": null, "chunk_id": "32379185-ebde-5683-b15e-5e2a2313c9fc", "document_id": "3", "original_filename": "c0164f11eb264ac7a67924cf83716d72.md"}]`。
- **本轮收尾独立预算实测**：Qwen Embedding **`1/1`**、DeepSeek Chat **`2/2`**（`330+56` 与 `197+6`）、Qwen Chat **`0/0`**、Reranker **`0/0`**、自动重试 **`0/0`**。
- **最终健康核验**：六项 Native 服务全部 `active`，在途执行/回执/知识任务全 0，Redis DB 14 = 2 键（DB 0/15 = 0），Qdrant `shoppilot_knowledge_release_v1` `green` 1 Point（`shoppilot_knowledge_hybrid_v1` 2 Points 未改动），知识文件 SHA-256 `2ab295d5...309845` 未变，公网 HTTPS `/` 200、`/healthz` 200、未登录 API 401。ShopPilot 正式进入稳定维护期。
