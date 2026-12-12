# ShopPilot AI V1.1.0 — 最终生产增量发布与回滚 Runbook

- 更新时间：`2026-12-12 (Asia/Shanghai)`
- 适用目标：OCI Osaka ARM64 原生六服务（公网入口 `https://shop.wgqiang.com`）
- 上次归档的生产基线：`5fbc533455b1e5b6ae5544ac0415839fd99ef9f9`（V1 Limited Release）
- 发布目标：`7692affb529238e6002e3465c8d82d6f2f565eda`
- 当前发布状态为 **`V1_1_0_RELEASE = PARTIAL`**。生产运行原定 SHA。P4 对已有退货规则作了错误拒答，执行详情缺少工具名称。负责人选择保留原定 SHA。接管状态见 [当前项目交接](CURRENT_PROJECT_HANDOFF.md)。

---

## 1. 发布范围与提交基线（零数据库迁移）

ShopPilot AI V1.1.0 合并以下三批本地原子提交（均**不涉及数据库迁移**，不改动现有 MySQL V001–V004 表结构、Qdrant 正式集合与向量、Redis DB 14 及第三方依赖）：

1. **Batch 01**：`2c1a0fc2c577eec31bfceae40f4ae0a1125d07ee`（`feat(agent): add deterministic fast path and user-friendly execution errors`）
   - 独立简单对话零模型快速路径（问候/身份/能力/感谢，跨语言 45 向量契约 + NFKC/零宽字符清洗）；
   - 精细化错误码（`CAPABILITY_UNSUPPORTED`、`MISSING_BUSINESS_PARAM`）、安全中文文案白名单与分阶段耗时日志。
2. **Batch 02**：`47161c1903a846da086b803aea5e7c312d338a39`（`feat(agent): add product and order read-only business tools`）
   - 公共 V003 只读工具执行器 `InternalToolReceiptExecutor` 与四个只读商品/订单业务工具（`list_products`、`get_product_detail`、`list_orders`、`get_order_detail`）；
   - Java 特性开关 `execution.agent.catalog-tools.enabled`（默认 `false`）、Python 统一 6 工具 `ToolRegistry` 与前端 `assistantCapabilities.ts`。
3. **V1.1.0 Provider & Catalog 修复（功能提交 SHA）**：`f672c38bea84ef6ee39026c893ab182de8f9c697`（`feat(agent): add DeepSeek provider and repair catalog semantic contract`）
   - 正式支持 `LLM_PROVIDER=qwen` 与 `LLM_PROVIDER=deepseek`（复用 OpenAI 兼容流式客户端，按厂商适配 Thinking 参数与 `json_object`/`json_schema`，Java/Python SSE 协议白名单同步扩展为 `qwen`/`deepseek`）；
   - 完成 Catalog 语义契约四项根因修复（封闭枚举 `CatalogReview`、默认分页程序化、纯数字 ID 与 SKU/订单号互斥区分、结构化 Schema 稳定性优化）；
   - 千问 Embedding 独立配置（`KNOWLEDGE_EMBEDDING_API_KEY`、`text-embedding-v4`、1024 维）保持完全不变。

> **继续保持关闭**：`Typed v3`（`SEMANTIC_PLAN_MODE=legacy`）、多轮历史继承、Hybrid Retrieval、Reranker、库存查询、利润分析与所有写操作工具。

---

## 2. 发布前置门禁汇总（全部 PASS）

| # | 门禁项 | 状态 | 实测证据 |
| --- | --- | --- | --- |
| 1 | Batch 01 & Batch 02 工程验收 | **PASS** | 本地原子提交 `2c1a0fc`、`47161c1` |
| 2 | Provider 最终代码审查与 A1–A8 历史输出全量重放 | **PASS** | 11 文件审查通过；A1–A8 四类历史重放断言全通过 |
| 3 | 全量离线回归测试 | **PASS** | Python **5,107/5,107**、Java **2,491/2,491**、Frontend **12/12** + `vue-tsc` + `vite build` |
| 4 | 真实 DeepSeek 业务工具验收（A1–A8） | **PASS** | `deepseek-flash` **8/8 PASS**（30/30 请求、A1–A7 2.66s–4.16s、A8 1.13s、0 安全违约） |
| 5 | 真实 DeepSeek RAG 兼容性验收（R1–R3） | **PASS** | 真实 DeepSeek + 真实隔离 Qdrant 1.20.2 + Fake Embedding **3/3 PASS**（5/6 请求、R1 1.69s / R2 0.88s / R3 1.48s、P05/Finish HMAC/跨租户隔离/含商品词不劫持全通过、0 安全违约） |
| 6 | 正式发布授权与 GitHub 快进 | **PASS** | 已授权，已从远端读回发布目标 SHA |
| 7 | OCI 基线、发布前备份及生产 DeepSeek 配置 | **PASS** | 已核对运行制品、完成加密回验和隔离 MySQL 恢复，已确认新进程加载配置 |
| 8 | 公网业务验收 | **PARTIAL** | 双角色页面隔离、旧历史、零调用快速路径及 P1、P2、P3、P5 通过。P4 引文筛选与工具名称展示未通过 |

---

## 3. 生产配置变更清单（严禁整文件覆盖）

> 从本机 `deploy/.env.local` 仅提取下表所需的 LLM 配置，经 SSH 标准输入定向更新生产 `EnvironmentFile`。原文件先纳入加密回滚备份，原位替换后核对 `root` 所有权与 `0600` 权限。密钥禁止进入命令行、日志、普通临时文件和 Git。

### 3.1 允许新增/修改的生产配置项

| 目标服务 | 变量 / 配置项 | V1 现网值 | V1.1.0 目标值 | 备注 |
| --- | --- | --- | --- | --- |
| `agent-python` | `LLM_PROVIDER` | `qwen` | **`deepseek`** | 正式切换主语言模型厂商 |
| `agent-python` | `LLM_BASE_URL` | `https://maas.qianwenaiapi.com/compatible-mode/v1` | **`https://api.deepseek.com`** | DeepSeek 官方 OpenAI 兼容入口 |
| `agent-python` | `LLM_MODEL` | `qwen3.7-plus` | **`deepseek-flash`** | DeepSeek V4 官方在线模型 |
| `agent-python` | `LLM_ENABLE_THINKING` | `false` | **`false`** | Adapter 转换为 `thinking={"type":"disabled"}` |
| `agent-python` | `LLM_API_KEY` | 千问 Chat Key | **DeepSeek 官方 API Key** | 经授权通过 SSH 标准输入更新，旧值随配置加密备份 |
| `agent-python` | `J01_FAST_PATH_ENABLED` | 未设置（默认 `false`） | **`true`** | 待双端升级完成后在 Step 4 启用 |
| `backend-java` | `execution.agent.catalog-tools.enabled`（或对应环境变量 `EXECUTION_AGENT_CATALOG_TOOLS_ENABLED`） | 未设置（默认 `false`） | **`true`** | 先以 `false` 启动新版 Java，双端就绪后在 Step 4 启用 |

### 3.2 必须严格原样保留的生产配置（禁止修改或覆盖）

- 生产 **MySQL** 连接地址、库名（归档预期 `shop_pilot_v1_release`）、账号、密码与 UTC 配置；
- 生产 **Redis DB 14** 连接地址、密码与数据库编号；
- 生产 **Qdrant** 地址、API Key、正式集合名称（归档预期 `shoppilot_knowledge_release_v1`）与索引配置；
- 生产 **知识库原件存储目录**（归档预期 `/var/lib/shoppilot/knowledge-release-v1`）与 `KNOWLEDGE_SOURCE_PROOF_KEY`；
- 生产 **千问 Embedding 凭据**（`KNOWLEDGE_EMBEDDING_API_KEY`）；
- 生产 **Java / Python 内部服务认证密钥**（`JAVA_TO_PYTHON_SERVICE_KEY`、`PYTHON_TO_JAVA_SERVICE_KEY`）；
- 既有 `SEMANTIC_PLAN_MODE=legacy`、`J01_CONTEXT_ENABLED=false`、`KNOWLEDGE_HYBRID_ENABLED=false`、`KNOWLEDGE_RERANK_ENABLED=false`、`KNOWLEDGE_ARCHIVED_DOCUMENTS`、Nginx/TLS、UFW 与 WireGuard 安全配置。

---

## 4. Java / Python 协议兼容与发布前准备

从实际 systemd 单元、drop-in 与运行进程核对 Frontend、Java、Python 入口和存储。Limited V1 脚本记录的应用单元为 `shoppilot-backend`、`shoppilot-agent` 与 `shoppilot-frontend`，环境文件为 `/etc/shoppilot/shoppilot-release-v1.env`。下面涉及单元的操作以现场核验结果为准。

### 4.1 混部兼容性约束
- **新 Java（`catalog-tools.enabled=false`）+ 旧 V1 Python**：兼容（仅签发 V1 4/5 动作，接收 `"qwen"`）。
- **新 Java（`catalog-tools.enabled=false`）+ 新 Python（`J01_FAST_PATH_ENABLED=false`，`LLM_PROVIDER=qwen|deepseek`）**：兼容（新版 Java 已认可 `qwen` 与 `deepseek`）。
- **禁止组合**：`catalog-tools.enabled=true` + 旧 Python；`J01_FAST_PATH_ENABLED=true` + 旧 Java；`LLM_PROVIDER=deepseek` + 旧 Java（旧 Java `RealExecutionResultReader` 仅接受 `"qwen"`）。

### 4.2 应用产物备份与运行任务排空
发布过程存在重启中断与配置加载偏差等工程风险，变更前须先完成：
1. **应用产物与配置备份**：备份现网 V1 `backend-java` JAR、记录现网 `agent-python` Commit SHA（`5fbc533455b1e5b6ae5544ac0415839fd99ef9f9`）、备份现网 Nginx `frontend/dist` 静态目录及 Java/Python systemd 环境配置文件（权限 `600`，记录 SHA-256，绝不打印明文凭据；妥善保全原千问 `LLM_API_KEY` 以便回滚）。
2. **运行任务排空**：只读核查 MySQL `agent_execution`（`status='RUNNING'` 归零）与 `agent_tool_receipt`（`tool_status='PENDING'` 归零），确认无在途流式 SSE 请求后进入切换。
3. **一致性备份**：在现网 Native 业务 API 暂停新写入，保留 Nginx 单元启动所需的 `/healthz`，并核实 SSE、后台知识入库、执行、回执和其他写入已排空。记录统一时间边界，完成现网应用制品及配置、MySQL、Qdrant 集合快照、知识原件和 Redis 恢复信息的独立备份。通过既有加密机制保护敏感内容，核对清单、解密归档、SHA-256、binlog 坐标、表与 Point 计数，并在隔离范围验证恢复。旧版采集脚本的 Docker 维护入口与旧库名须按生产实际复核。 [MySQL 备份文档](https://dev.mysql.com/doc/refman/8.0/en/mysqldump.html) · [Qdrant 快照文档](https://qdrant.tech/documentation/operations/snapshots/)

---

## 5. 受控发布顺序（获负责人正式授权后执行）

1. **Step 1 — 同步源码与构建候选制品（不重启现网）**：
   - 使用既有 OCI 安全同步路径取得目标提交。既有接管曾使用经 SHA-256 核验的 bundle 导入原始提交；直接远端读取可用时也可取得同一 SHA。核验快进关系和精确目标。
   - 在独立候选目录构建 Java JAR 和 Frontend `dist`，以独立 Python 源码和运行环境验证 `app.main` 导入及依赖完整性，记录 SHA 与校验和。排空后再快进或切换现用路径，避免覆盖运行中的 Python 文件。
2. **Step 2 — 部署新版 Java（新目录开关保持 `false`）**：
   - 确认排空与备份完整性检查完成，`execution.agent.catalog-tools.enabled=false`；切换新版 JAR并重启现场核验的 Java 单元；
   - 核验 `systemctl is-active` = `active`、`/actuator/health` = `UP`、启动日志无报错。
3. **Step 3 — 部署新版 Python 并定向切换 DeepSeek Chat 配置（快速路径暂保持 `false`）**：
   - 定向更新生产 `EnvironmentFile` 的目标 Provider、URL、模型、Thinking 与 `LLM_API_KEY`，移除 DeepSeek 不支持的 `LLM_THINKING_BUDGET`。核验第 3.2 节所有保留项；保持 `J01_FAST_PATH_ENABLED=false`；
   - 重启现场核验的 Python 单元，核验 `systemctl is-active` = `active` 与本机 `/health` 200 OK。
4. **Step 4 — 两端特性开关按序启用**：
   - 先将 Java 配置设为 `execution.agent.catalog-tools.enabled=true`，重启 `shoppilot-backend-java.service` 并核验实际配置生效与健康；
   - 再将 Python 配置设为 `J01_FAST_PATH_ENABLED=true`，重启 `shoppilot-agent-python.service` 并核验实际配置生效与健康。
5. **Step 5 — 更新 Frontend 静态产物**：
   - 切换 Nginx 指向新版 `frontend/dist`（保留 V1 `dist` 备份），执行 `nginx -t && systemctl reload nginx`。不改动 UFW、WireGuard 或 TLS 配置。

---

## 6. 公网点验与新旧持久化兼容检查

1. **公网点验（`https://shop.wgqiang.com`）**：
   - 六项原生服务全部 `active`，`/actuator/health` = `UP`；
   - `MERCHANT_ADMIN`（`qiang`）与 `SYSTEM_ADMIN`（`shop-root`）登录及 `/admin` 路由隔离正常；
   - 快速路径：`你好？`、`你能做什么？` 正常 `SUCCEEDED`、零 Token 消耗；
   - 新业务工具：`我的店铺现在有什么商品？`、`我最近有哪些订单？` 正常 `SUCCEEDED`（不报 `PARAM_INVALID`）；
   - 既有能力：销售额查询、`知识库：` 问答（含来源快照）正常通过；
   - 未开放能力：`看看库存不足的商品` 返回 `FAILED` + `CAPABILITY_UNSUPPORTED` 友好提示。
2. **新旧回执与历史消息兼容检查（发布后及回滚前必查）**：
   - `chat_message`：V1 已提交销售消息、带 `sources_json` 的知识库历史消息与 V1.1 新消息均可通过 `/api/v1/conversations/{id}/messages` 完整读取；
   - `agent_execution`：含 `model_provider='qwen'` 的 V1 历史执行记录与含 `model_provider='deepseek'`、快速路径（`prompt_tokens=null`）的 V1.1 执行记录均可正常读取（经代码审查确认，旧版 V1 查询接口 `AgentExecutionMapper` 不按 `model_provider` 白名单过滤历史行，回滚至 V1 后已提交的 V1.1 历史消息与执行记录仍可只读展示）；
   - `agent_tool_receipt`：旧 `get_sales_summary` 与新 4 个商品/订单回执均无 `PENDING` 残留。

真实公网冒烟前验证出站硬计数。按源码上界，P1、P2、P3、P5 每轮最多 6 次 Chat，显式知识路径 P4 最多 2 次，合计保守上界 26 次。SDK 的零自动重试配置无法将五轮总量限制到 18 次。为这些验收执行在 HTTP 派发前保留计数，计入失败与超时，至多放行 18 次 DeepSeek Chat 和 P4 的 1 次千问 Embedding，拒绝其他验收出站及自动重试。V1 曾使用受控入口与本机持久化计数，可复用其校验方式；先验证当前版本所有 HTTP 路径均受计数覆盖。预算无法验证，或剩余预算不足以安全开始下一场景时，停止付费验收并记录缺口。

---

## 7. 完整回滚方案

> **回滚红线**：**关闭特性开关仅用于紧急停用新能力，不等于已经完成应用回滚；每一步回滚均必须核验实际配置文件生效、服务已重启加载并完成业务点验。** 本方案不宣称零风险或保证固定秒级回滚。

> 回滚顺序必须与升级相反：**排空在途任务 → 回滚 Frontend → 关闭开关并恢复 Python（代码 + 原 Qwen 配置）→ 恢复 Java（旧 JAR + 默认配置）**，严禁在 Python 仍运行 `LLM_PROVIDER=deepseek` 或 `J01_FAST_PATH_ENABLED=true` 时先回滚 Java。

1. **排空在途执行**：等待 MySQL `agent_execution` 中 `status='RUNNING'` 与 `agent_tool_receipt` 中 `PENDING` 归零。
2. **回滚 Frontend**：恢复 Nginx 指向备份的 V1 `frontend/dist`，执行 `nginx -t && systemctl reload nginx`。
3. **回滚 Python 与恢复原 Qwen Provider 配置**：
   - 先确认新版 Java 已重新加载 `execution.agent.catalog-tools.enabled=false`，再将 Python 运行入口切回预先核验的 V1 源码和对应环境；
   - 将 Python 生产 `EnvironmentFile` 恢复为原 Qwen 配置：`LLM_PROVIDER=qwen`、`LLM_BASE_URL=https://maas.qianwenaiapi.com/compatible-mode/v1`、`LLM_MODEL=qwen3.7-plus`、`LLM_ENABLE_THINKING=false` 及备份的原千问 `LLM_API_KEY`，移除/关闭 `J01_FAST_PATH_ENABLED`（设为 `false`），核验千问 `KNOWLEDGE_EMBEDDING_API_KEY` 与 Redis/Qdrant 配置不变；
   - 重启现场核验的 Python 单元，核验 `systemctl is-active` = `active`、日志确认加载旧版本与 Qwen 配置、本机 `/health` 200 OK。
4. **回滚 Java 应用制品与开关**：
   - 在 Java 生产配置中移除/关闭 `execution.agent.catalog-tools.enabled`（设为 `false`）；
   - 恢复备份的 V1 `backend-java` JAR（核对 SHA-256 与备份清单一致）；
   - 重启现场核验的 Java 单元，核验 `systemctl is-active` = `active`、启动日志版本与 `/actuator/health` = `UP`。
5. **回滚后点验**：确认双角色登录、V1 历史消息与 V1.1 期间新增的历史消息/执行记录均可正常只读查询、V1 销售统计与 `知识库：` 问答恢复正常。本次无数据库迁移，无需执行任何数据库结构回滚。

---

## 8. 真实模型与 RAG 兼容性验收归档摘要

- **DeepSeek A1–A8 业务工具验收（2026-12-12）**：`8/8 PASS`，消耗 `30/30` DeepSeek Chat（Prompt 29,945 / Completion 1,875），Qwen=0 / Embedding=0 / Rerank=0 / retries=0，四项安全门禁均 `0`，隔离库 15 表与 Redis DB 15 清理归 `0`。
- **DeepSeek R1–R3 RAG 兼容性验收（2026-12-12）**：`3/3 PASS`，消耗 `5/6` DeepSeek Chat（Prompt 1,297 / Completion 146），Qwen=0 / 真实 Embedding=0 / Rerank=0 / retries=0：
  - `R1`（`知识库：退货规则是什么？`）：`SUCCEEDED`，`2` 次调用，`1.69s`，命中 `store-return-policy.md`，SSE `sources` 与 V14 持久化一致；
  - `R2`（`知识库：航天退税审批细则是什么？`）：`SUCCEEDED`，`1` 次调用，`0.88s`，准确拒答且 `sources=[]`；
  - `R3`（`知识库：本店商品退货规则是什么？`）：`SUCCEEDED`，`2` 次调用，`1.48s`，不被商品目录路由或快速路径劫持，精准命中商家 A 文档、零跨租户泄露（跨商家文档详情返回 404）；
  - 临时 Qdrant 集合已自动删除，隔离库 15 表与 Redis DB 15 清理归 `0`。
