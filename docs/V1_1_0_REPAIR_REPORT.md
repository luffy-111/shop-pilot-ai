# ShopPilot AI V1.1.0 遗留问题修复报告

2026-12-12（Asia/Shanghai）。**`V1_1_0_REPAIR = PASS`**。本地修复与固定测试环境的真实组件联验均已通过。

## 接手基线

本地 `main`、HEAD 与本地远端跟踪引用 `origin/main` 均为 `7692affb529238e6002e3465c8d82d6f2f565eda`，与上次归档的 OCI 运行制品 SHA 一致。本轮按本地授权复查发布证据，未重新登录 OCI 或探测公网。上次发布涉及快速路径、商品与订单只读工具、DeepSeek 适配及发布记录，本轮只修改引文筛选和执行状态投影。 [当前交接](CURRENT_PROJECT_HANDOFF.md) · [生产发布记录](V1_1_0_RELEASE_REPORT.md)

接手时暂存区为空。工作区已有 `docs/V1_1_INCREMENTAL_RELEASE_RUNBOOK.md` 修改及未跟踪的 `docs/CURRENT_PROJECT_HANDOFF.md`、`docs/V1_1_0_RELEASE_REPORT.md`，均已保留。

## RAG 引文筛选

前缀问答把“知识库”标记后的原始 Query 送入门店知识工具。稠密检索以可信商家条件查询 Qdrant，候选经 Java P05、Python 签名正文回查及复验后交给 `bounded_quotes()`。原筛选只去掉通用疑问句尾，会把“本店退货规则”整体作为字面锚点。上次生产只读对照已证实，同一可信片段用“本店退货规则是什么”筛得 0 条，去掉“本店”筛得 1 条。

本轮在引文筛选增加一个有界的门店退货问法分支，覆盖“本店”“我们店铺”“店里的商品”和泛指商品的退货期限改写。分支要求完整片段内出现退货规则或期限标题及明确期限陈述，保留原文和例外条款，冲突期限与截断片段拒绝。带具体商品、额外条件或未解析指代的问法沿用原有字面门禁。“这个商品”没有商品标识时，现有门店通用规则不足以判定该商品的资格。

原 Query 继续参与检索、工具参数校验和 Finish 签名。Qdrant 租户过滤、P05、原文签名、模型编号选择及 Java Finish 验签和 READY 行锁复核沿用原实现。离线用项目既有退货片段和等价夹具覆盖原文引用、中文改写、无证据和不相关问题拒答、跨商家候选、篡改和不完整证据。 [引文筛选](../agent-python/app/knowledge/answering.py) · [RAG 设计与证据约束](PHASE10_RAG_PLAN.md)

## 执行详情工具名

Python 工具注册表和 P02 调用已把工具名写入 Java V003 回执，前端也已读取状态快照的 `tool_names`。缺口在 Java 执行状态 DTO/API，原状态读链只读取执行行和助手消息定位。

Java 在属主读取成功后的同一只读事务中，通过执行 ID、商家和用户查询 `agent_tool_receipt`。投影只返回有完成时间的回执名称，按 `tool_seq` 排序，保留重复调用及失败结果。仅有待处理回执或没有回执时返回 `[]`。V1 和 V2 状态响应新增同一个字段，保持旧字段和权限语义。没有 Schema 迁移、主动工具调用或前端改动。 [API V16](API.md#v16-获取执行状态--get-apiv1agent-executionsexecution_id)

## 文件清单

| 修改文件 | 原因 |
| --- | --- |
| `agent-python/app/knowledge/answering.py` | 对经核验的中文退货问法增加有限引文匹配 |
| `agent-python/tests/test_knowledge_answering.py` | 增加原文、指代、期限、拒答和真实检索逻辑搭配替身的回归 |
| `backend-java/src/main/java/com/shoppilot/backend/mapper/AgentToolReceiptMapper.java` | 按属主和回执序号读取已完成工具名 |
| `backend-java/src/main/java/com/shoppilot/backend/service/AgentExecutionStatusService.java` | 在原状态只读事务和恢复重读中装配回执摘要 |
| `backend-java/src/main/java/com/shoppilot/backend/vo/ExecutionView.java` | 序列化不可变的 `tool_names` 字符串数组 |
| `backend-java/src/main/java/com/shoppilot/backend/controller/AgentExecutionStatusController.java` | V2 状态响应使用同一字段 |
| `backend-java/src/test/java/com/shoppilot/backend/controller/AgentExecutionStatusControllerTests.java` | 核对商品、订单、失败、空数组、多个工具顺序及跨商家拒绝 |
| `backend-java/src/test/java/com/shoppilot/backend/persistence/ExecutionStatusIT.java` | 增加真实回执排序、重复、待处理回执和属主隔离用例 |
| `docs/API.md` | 补充状态字段与 JSON 契约 |

本轮修改 9 个已有文件，共增加 207 行、删除 36 行。新增文件为本报告，删除文件为 0。上轮已有的发布文档变更未计入。测试日志和临时 MySQL 数据目录位于已忽略的 `runtime-data/v11-local-repair/`。

## 测试结果

| 范围 | 执行 | 通过 | 失败 | 错误 | 跳过 | 新增用例 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Python 全量 pytest，测试进程限制为环回连接 | 5,120 | 5,120 | 0 | 0 | 0 | 13 |
| Java 首轮，测试 JVM 缺少 JDK 17 启动参数 | 2,494 | 2,117 | 1 | 376 | 0 | 3 |
| Java 补齐 JDK 17 启动参数后全量重跑 | 2,494 | 2,494 | 0 | 0 | 0 | 3 |
| Java 增加成功对话空数组回归后的最终全量 | 2,495 | 2,495 | 0 | 0 | 0 | 4 |
| 前端单元 | 12 | 12 | 0 | 0 | 0 | 0 |
| 前端 TypeScript 检查与 Vite 构建 | 2 个步骤 | 2 | 0 | 0 | 0 | 0 |
| 本地 MySQL 9.6 隔离 SQL 夹具，通过命名管道且关闭 TCP | 4 | 4 | 0 | 0 | 0 | 4 项补充断言 |

Python 全量覆盖 RAG 与 Qdrant 替身、Agent Tool Registry、J01 历史输入、SSE 及编排。Java 最终全量包含执行状态接口、P05、Finish 签名与提交、业务工具和 Phase 11 离线路径。补充 SQL 把现有 V001/V003 建表定义应用到一次性 `shop_pilot_auth_test`，验证代码内的真实查询，覆盖排序、重复、失败及待处理回执、空数组、跨商家和同商家不同用户。未连接现有业务数据库。

以上数据来自上一轮本地修复，固定环境的后续执行结果见下节。Phase 11 历史继承的真实 Provider 专项属于独立验收范围。

## 固定环境最终集成验收

2026-12-12（Asia/Shanghai）。在开发虚拟机 `luffy-vm` 核对 MySQL **8.0.46**、专用库与账号 `shop_pilot_auth_test`、库级授权及 UTC 会话。Redis 通过 `CLIENT INFO` 确认本连接为 **DB 15**。Qdrant **1.20.2** 经既有开发 SSH 别名端到端转发到回环，索引和读取仅使用本轮随机测试集合。知识原件使用本轮单独的临时目录。

| 阶段 | 执行 | 通过 | 断言失败 | 启动／运行错误 | 跳过 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `KnowledgeIngestionHttpIT#v11Batch02CatalogToolsAndFastPathCoexistWithRag` | 1 | 1 | 0 | 0 | 0 |
| `V11Batch02CatalogToolsIT` 商品、订单与状态 HTTP 矩阵 | 1 | 1 | 0 | 0 | 0 |
| `ExecutionStatusIT` 首次启动（Codex，缺少隔离内部服务密钥） | 1 | 0 | 0 | 1 | 0 |
| `ExecutionStatusIT` 补齐隔离配置后复验（Codex） | 4 | 4 | 0 | 0 | 0 |
| `ExecutionStatusIT` 接管后独立复验（Gemini） | 4 | 4 | 0 | 0 | 0 |

最终六项验收均通过，最终失败、错误和跳过均为 0；接管后独立复验 4 项亦全部通过。按历史全部尝试计共 11 项，其中 1 项为已定位并修正的 `ExecutionStatusIT` 首次启动错误。

### Codex 中断与 Gemini 接管恢复记录

Codex 达到使用额度上限后由 Gemini 按检查点接管收尾。接管核查确认：

1. Git HEAD 与 `origin/main` 保持 `7692affb529238e6002e3465c8d82d6f2f565eda`，暂存区为空，工作区保留全部既有修改（含 `ExecutionStatusIT` 复用的 `AuthIntegrationTarget.isolateSpringApplication` 隔离配置），无残留测试进程，原有临时 SSH 隧道已正常关闭。
2. Codex 在额度耗尽前已实际完成 `ExecutionStatusIT` 隔离配置修复、首次复验（4/4 通过）及快照记录（`status.log`、`after-status.json`）。为确保最终交付证据完整且经接管方独立实测确认，Gemini 未重跑已通过的 RAG 与商品/订单联验，仅建立受控临时回环 SSH 隧道（`127.0.0.1:6333 -> 127.0.0.1:6333`）进行测试前快照校验，独立重跑 `ExecutionStatusIT`（4/4 通过，日志见 `runtime-data/v11-repair-integration/gemini-status.log`），随后完成测试后基线比对并关闭临时隧道。
3. 隔离配置通过 `AuthIntegrationTarget.isolateSpringApplication` 为单次测试 JVM 生成随机合成内部服务密钥，未打印、记录或修改任何生产密钥与环境变量。

### RAG 与商品/订单/执行状态验收明细

RAG 组共记录 14 次 SSE，六次发布经核验的来源，四次对不相关、文档未覆盖、缺少商品标识或文档失效问题拒答。原文关键词、“本店”、“我们店铺”和退货期限改写均命中原有规则，并保留定制商品例外。P05 双向拒绝异商家候选，双方答案只引用各自原件。来源签名被篡改时检索拒绝引用。Python 选中来源后、Java Finish 前将文档改为失效，Java 返回 `PERSISTENCE_FAILED`，SSE 未发布助手引用。V14 持久化来源与成功 SSE 一致。

商品、订单矩阵（`V11Batch02CatalogToolsIT`）通过同次 V16 HTTP 响应和 MySQL 回执对照校验 `tool_names`、无回执的 `[]` 和跨商家 404（`data: null`）。同一 P02 调用 ID 重复提交仅保留一条回执。

Execution 状态联验（`ExecutionStatusIT` 配合 `V11Batch02CatalogToolsIT` 与 `AgentExecutionStatusControllerTests`）覆盖全部 11 项要求：Execution 创建、RUNNING → SUCCEEDED / INTERRUPTED 状态更新与并发 Finish 竞态、工具回执持久化、Java Execution Detail API 查询（V1/V2 同字段与前端 `frontend/src/types/assistant.ts` 契约一致）、`tool_names` 准确返回、多工具按 `tool_seq` 排序返回（`list_orders`、`list_products`、`list_orders`）、重复调用不丢失、失败回执保留且排除 PENDING 回执、无工具执行返回 `[]`、跨商家与同商家异用户均不可访问（`RESOURCE_NOT_FOUND` / HTTP 404）、跨商家回执查询返回空且不泄露。

### 测试前后数据快照与清理核验

| 状态项 | 执行前（`before.json`） | RAG 组清理后 | 回执组清理后 | Codex 状态复验后 | Gemini 接管前（`gemini-before.json`） | Gemini 复验清理后（`gemini-after-status.json`） |
| --- | --- | --- | --- | --- | --- | --- |
| MySQL 测试库 15 张 InnoDB 表 | 各 0 行 | 各 0 行 | 各 0 行 | 各 0 行 | 各 0 行 | 各 0 行 |
| Redis DB 15 | 0 键 | 0 键 | 0 键 | 0 键 | 0 键 | 0 键 |
| 开发 Qdrant（1.20.2） | `shoppilot_knowledge_hybrid_v1` 为 1 Point | 同一集合 1 Point，临时集合已删除 | 同一集合 1 Point | 同一集合 1 Point | 同一集合 1 Point | 同一集合 1 Point |
| 知识原件临时目录（`shoppilot_b*_it_*`） | 0 个验收文件 | 0 残留 | 0 残留 | 0 残留 | 0 残留 | 0 残留 |

RAG 临时测试集合 `shoppilot_b05_it_c45547b16a9047d0900476421826d12b` 已由原夹具删除，原有 Qdrant 集合 `shoppilot_knowledge_hybrid_v1` 及 1 个 Point 保持原样未修改。Python 验收进程正常退出，注册表清零，临时 SSH 隧道已关闭且本地 `6333` 端口无残留监听。六份快照（`before.json`、`after-rag.json`、`after-receipts.json`、`after-status.json`、`gemini-before.json`、`gemini-after-status.json`）的 SHA-256 均为 `01cc14cf9caaeb3123755b47d0f8a85d904e3cbe566c7064ae6a8663cb7f302b`。快照与日志（`rag.log`、`receipts.log`、`status.log`、`gemini-status.log`）保存在本地忽略目录 `runtime-data/v11-repair-integration/`（其中 `knowledge-tmp/` 仅含 3 个先前测试 JVM 生成的 `mockitoboot*.jar` 临时文件，无知识验收文件残留）。

### 接管后定向回归

在复用既有全量统计（Python 5,120 / Java 2,495 / 前端 12 + 构建）基础上，Gemini 补充定向回归：

| 范围 | 执行 | 通过 | 失败 | 错误 | 跳过 |
| --- | ---: | ---: | ---: | ---: | ---: |
| Python 定向回归（`test_knowledge_answering.py`、`test_knowledge_retrieval.py`、`test_v1_1_batch02_catalog_tools.py`、`test_j01.py`） | 142 | 142 | 0 | 0 | 0 |
| Java 定向回归（`AgentExecutionStatusControllerTests`） | 26 | 26 | 0 | 0 | 0 |
| 前端单元测试（`npm run test:unit`） | 12 | 12 | 0 | 0 | 0 |
| 前端 TypeScript 检查与 Vite 构建（`npm run build`） | 2 个步骤 | 2 | 0 | 0 | 0 |

本轮仅补充 `KnowledgeIngestionHttpIT` 的中文问法及知识证据断言、`V11Batch02CatalogToolsIT` 的 HTTP 回执对照与跨商家断言，以及 `ExecutionStatusIT` 的隔离启动配置。业务实现沿用上一轮修复。Chat 与 Embedding 都由替身处理，RAG 模式为 `dense`，实际 Provider 出站为 0。

本地复验可在三个模块目录分别运行以下命令。Python 所列用例使用替身传输，Java 命令仅运行常规 Surefire 测试。

```powershell
# agent-python
.\.venv\Scripts\python.exe -m pytest -q tests/test_knowledge_answering.py tests/test_knowledge_retrieval.py tests/test_v1_1_batch02_catalog_tools.py tests/test_j01.py

# backend-java
mvn.cmd -o -B -ntp '-Daether.syncContext.named.factory=rwlock-local' '-DargLine=-Djdk.httpclient.disableRetryConnect=true -Djdk.httpclient.enableAllMethodRetry=false' test

# frontend
npm.cmd run test:unit
npm.cmd run build
```

## 出站、Git 与部署

### Provider 实际调用次数

| Provider | 实际调用次数 |
| --- | ---: |
| DeepSeek Chat | 0 |
| Qwen Chat | 0 |
| Embedding | 0 |
| Reranker | 0 |

### Git 最终状态与生产隔离

- 本地 `HEAD`、`main` 与 `origin/main` 均保持 `7692affb529238e6002e3465c8d82d6f2f565eda`。
- 暂存区为空，提交、推送、打标签均为 0，未执行 `reset` / `clean` / 覆盖。
- 工作区保留全部 12 个既有已修改跟踪文件及 3 个未跟踪文档（`docs/CURRENT_PROJECT_HANDOFF.md`、`docs/V1_1_0_RELEASE_REPORT.md`、`docs/V1_1_0_REPAIR_REPORT.md`）。
- `git diff --check` 通过。
- OCI Osaka 生产服务、生产数据库、生产环境变量、Nginx 公网入口及 Docker 回滚资产均未触碰，V1.1.0 继续在公网运行。

### 未解决问题与后续范围

本轮 `V1_1_0_REPAIR` 修复及测试环境集成验收范围内无未解决阻塞项（**`V1_1_0_REPAIR = PASS`**）。以下属于需单独授权的后续阶段事项，不纳入本轮测试环境验收：

1. 公网生产部署与实网出站复验：需获单独部署及出站授权后，在生产环境按发布门禁核对既有执行 13、14 的 `tool_names`，并复验原 P4 与无证据问法。
2. Phase 10 生产启用门禁（仍为 `NOT_READY`）及 Phase 11 Stage 3 真实 Qwen 语义验收与盲测（仍为 `OPEN`），维持独立授权推进。

本轮验收结束，停止并等待负责人审核。
