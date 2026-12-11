# ShopPilot AI V1 全栈联验汇总

**日期：2026-12-06**
**分支 / HEAD：`main` / `2b2082225c8c5e8984958c85af866d7a68f378d7`**
**本轮：V1 Integration 04（集中回归与工程收尾）**
**结论：未发现 V1 阻塞缺陷；具备进入 V1 Final UI 与产品体验优化的条件。**

## A. Integration 01～03 汇总结果

| 联验 | 范围 | 结果 | 说明 |
|---|---|---|---|
| Integration 01 | 真实 Chrome + Vue + Java + MySQL + Redis；无模型 | **PASS** | 6/6 浏览器场景通过：认证、401/403、经营概览、商品、订单、跨商家隔离；15 张测试表与 Redis DB 15 恢复基线 |
| Integration 02 | 真实 Qwen + 真实 Java/Python/MySQL/Redis；浏览器 | **PARTIAL** | 共 4 次真实 Qwen 请求。A 场景（销售额）后端通过，但浏览器证据缺失；B 场景（付款订单数）浏览器与后端通过。保持 PARTIAL，不重跑、不改写 |
| Integration 03 Stage A | 真实 Chrome/Vue/Java/Python/MySQL/Redis/Qdrant；Chat/Embedding/Rerank 为网络替身 | **PASS** | 4 份文档、4 个 Qdrant 点、P05 4/4、无命中拒答；按负责人交接结论，本轮未重跑 |
| Integration 03 Stage B | 全部真实 Provider | **PASS** | 2 次 Qwen、2 次 Embedding、1 次 Rerank；文档索引、检索、重排、P05、Finish、SSE、V14/V16 与浏览器引用一致 |
| Phase 11 Stage 3 | 真实 Qwen 语义质量 | **OPEN** | 未因 Integration 03 通过而关闭 |
| Phase 10 生产启用 | 生产准入 | **NOT_READY** | 未因单文档 Stage B 通过而改变 |

### 证据分类

| 证据类型 | 已覆盖 | 未完成 |
|---|---|---|
| 真实浏览器联验 | Integration 01 六场景、Integration 02 B、Integration 03 Stage A/B | Integration 02 A 场景浏览器证据 |
| 真实 Java/Python 服务 | Integration 02 live、Integration 03 Stage A/B | 未新增 |
| 真实 MySQL/Redis | Integration 01/02/03 全部 | 未新增 |
| 真实 Qdrant | Integration 03 Stage A/B | 多文档、PDF 真实 Embedding、长期索引切换 |
| 模型网络替身 | Integration 02 dry、Integration 03 Stage A | 未新增 |
| 真实 Qwen/Embedding/Rerank | Integration 02 live Qwen；Integration 03 Stage B 三者联合 | Phase 11 Stage 3 A3/A4 语义质量 |
| 生产启用条件 | 单文档真实链路 | 检索质量、容量、跨主机、部署与安全复核 |

归档位置：

- `backend-java/target/v1-integration01/`
- `backend-java/target/v1-integration02/`
- `backend-java/target/v1-integration03/20261206-195517-014-stageb/`
- 独立专项报告：[Integration 03 Stage B](INTEGRATION03_STAGEB.md)

这些目录被 Git 忽略，可能随 `target/` 清理；正式结论以本报告和专项报告为准。

## B. 实际发现的 V1 阻塞问题

**本轮未发现 V1 发布阻塞缺陷。**

### Runtime 原会话再准入

V1 联调时已核查 `AgentExecutionRegistry`、`AgentExecutionRuntime`、`AgentExecutionRemediationTests`、`AgentExecutionNeverStartedRecoveryTests` 及当时的 `ExecutionRecoveryIT` 和 Phase 11 归档。当时的限制如下。

- 独立过期恢复会提交 `INTERRUPTED` 并撤销 Grant，但原 Java Runtime 可能仍保留同会话的保护登记；原会话后续请求返回 409 `CONVERSATION_BUSY`，直到 JVM 重启或未来实现持久态对账。
- 该保护只在 Start/Finish 结果未证明时保留，例如写库/提交失败、P01 摘要不匹配、Finish 证据拒绝等。正常成功、认证拒绝和已提交终态冲突均会释放登记。
- 影响范围是单个原会话；新建会话不受影响。它是 fail-closed 的可靠性限制，不是数据损坏、越权或跨商家泄漏。
- 稳定复现证据：`AgentExecutionRemediationTests#writeStageOrUnprovenFailuresRemainProtectedWithoutReplay`；既有 `ExecutionRecoveryIT` 与 Phase 11 归档记录恢复后原会话 409。
- **V1 联调结论为非阻塞 P1。** 2026-12-11 已独立完成持久终态、旧 Grant 撤销与本地资源退出对账的真实隔离复验，状态更新为 `CLOSED`。 [Runtime Recovery P1 验收记录](PHASE11_AGENT_PLAN.md#runtime-recovery-p1-实施验收)

### V1 首帧丢失

保持现有策略，未新增接口或重放：

- 首帧丢失时不自动重发原提问。
- 不新增按 `client_request_id` 只读定位 Execution 的 API。
- 不实现 SSE 原流重放或 `Last-Event-ID`。
- 前端已有待确认、刷新历史、手动核对和 390px 布局测试。

**判定：非阻塞，按产品策略保留。**

## C. 已修复问题及根因

| 问题 | 根因 | 处理 |
|---|---|---|
| Stage B 启动脚本被 Qdrant 客户端警告终止 | PowerShell 5.1 将原生 stderr 包装为终止错误，`$ErrorActionPreference='Stop'` 使 Java 收尾中断 | 改用 `Start-Process` 分离 stdout/stderr；Qdrant loopback 警告在验收脚本中过滤 |
| 首次 dry-run 留下测试数据 | 上述中断使 Java 未执行清理 | 按精确商家/执行/文档 ID 和 Redis 前缀清理；后续 dry-run 与 live-run 自动恢复基线 |
| README 仍称前端“尚未初始化” | 文档停留在 Frontend 01 之前 | 更新为已实现登录、概览、商品、订单、AI 助手和知识库 |
| README 的 Phase 11 状态停留在 Batch 04-C 待批准 | 文档未同步 04-D | 更新为 Batch 04-d Stage 2-c `CLOSED`、Stage 3 `OPEN`、统一模式与历史继承默认关闭 |
| Frontend README 仍称知识库“保留导航入口” | 文档未同步 Frontend 04 | 更新为知识库文档管理已实现 |
| API 文档顶部仍称 V15/V16、Python、模型和 SSE 未实现 | 历史 v0.14 状态容易被误读 | 增加“当前实现状态（2026-12-06）”注记，历史记录保留 |
| API 文档的模型/Embedding 配置仍写“待确认” | Phase 10 已确认技术选型 | 更新为 Qwen、`text-embedding-v4`、`qwen3-rerank`、Qdrant 1.20.2、`knowledge-hybrid-v1`、`paragraph-v1` |
| `sources` 示例省略 `page` 且使用非 UUIDv5 `chunk_id` | 旧示例与已确认的 `SourceView` 契约不一致 | 改为合法 UUIDv5，并明确 `page`/`heading` 缺失输出显式 null |
| 首次 Java 定向测试出现 1 个初始化错误 | 测试命令缺少 JDK 17 要求的 JVM 启动参数 | 补齐 `-DargLine=-Djdk.httpclient.disableRetryConnect=true -Djdk.httpclient.enableAllMethodRetry=false` 后 31/31 通过；不计为产品失败 |

本轮未修改 Java/Python 业务代码，未调整认证、商家隔离、P05、Finish、Grant 或生产默认配置。

## D. 保留的非阻塞待办

1. **Runtime 恢复治理（P1 可靠性）**已于 2026-12-11 独立关闭。 [Runtime Recovery P1 验收记录](PHASE11_AGENT_PLAN.md#runtime-recovery-p1-实施验收)
2. **Integration 02 A 场景浏览器证据缺口**：保持 `PARTIAL`，不重跑真实 Provider；后续如需补齐，须单独授权。
3. **Phase 11 Stage 3**：真实 Qwen 语义质量、A3/A4 和盲测仍 `OPEN`。
4. **Phase 10 生产启用**：仍 `NOT_READY`；单文档真实链路不等于生产准入。
5. **Stage A 浏览器夹具差异**：历史断言存在 `sources: null` 与 `[]` 的差异；属于验收脚本问题，不是产品缺陷。
6. **真实检索质量**：单文档命中不能证明多文档召回、PDF 真实 Embedding、拒答阈值和跨商家隔离质量。
7. **Provider 用量可观测性**：Embedding/Rerank 客户端未暴露 `usage`，当前只能报告请求次数。
8. **首帧丢失与恢复文案**：策略正确，但用户提示位置和可读性仍待 V1 Final 优化。

## E. 回归测试结果

| 检查 | 结果 |
|---|---|
| TypeScript 类型检查 | **PASS**（`vue-tsc --noEmit`，退出码 0） |
| Vite 生产构建 | **PASS**（3923 个模块，生成 `dist/`） |
| SSE 单元测试 | **7/7 PASS** |
| Playwright 全量回归 | **95/95 PASS**（6 workers，29.9s） |
| Java Runtime 定向测试 | **31/31 PASS**（`AgentExecutionRemediationTests` 9、`AgentExecutionNeverStartedRecoveryTests` 22） |
| 真实 Qwen / Embedding / Rerank 请求 | **0**（本轮未调用付费 Provider） |
| Integration 02 / Integration 03 Stage B 重跑 | **0**（未重跑） |

Java 定向测试首次因缺少 JVM 启动参数出现 1 个初始化错误；补齐仓库要求的 `-DargLine` 后全部通过。该次失败属于测试命令环境，不是业务代码回归。

## F. 新增及修改文件

**新增：**

- `docs/V1_INTEGRATION_REPORT.md`（本报告）
- `docs/INTEGRATION03_STAGEB.md`（上一轮专项报告，保留）

**修改：**

- `README.md`：前端目录说明、Phase 11 状态、V1 联验索引、V15-A 历史边界澄清。
- `frontend/README.md`：知识库已实现说明。
- `docs/API.md`：当前实现状态、Phase 11 Stage 3 状态、模型/Embedding/重排配置、`SourceView`/`sources` 示例与 null 规则。

**未修改：**

- Java/Python 业务源码与测试源码。
- V003/V004 迁移文件。
- 认证、商家隔离、P05、Finish、Grant 及生产默认配置。
- 历史验收报告和有效归档。

## G. Git 状态

- 分支：`main`
- HEAD：`2b2082225c8c5e8984958c85af866d7a68f378d7`
- 暂存区：空
- 工作区：3 个已跟踪文档修改，2 个新增未跟踪报告；未 Commit、未 Push
- V003/V004：未修改

## H. V1 Final 产品体验优化清单

1. **待付款订单实付金额口径**：当前 `paid_amount` 为 null 时显示“—”，需明确“未支付/未产生实际支付”，避免与订单应付金额混淆。
2. **AI 助手知识库问答入口**：空会话欢迎区目前只展示销售示例，应增加知识库问题示例和入口提示。
3. **「知识库：」前缀引导**：明确何时需要显式前缀、统一模式默认关闭、无前缀问题的实际行为；避免用户误以为任何问题都能命中知识库。
4. **索引失败与无匹配提示**：知识库详情和助手拒答应给出可操作的用户文案、重试入口和下一步建议，不暴露内部错误码。
5. **页码/章节缺省展示**：来源没有真实页码或章节时只显示文件名，不编造位置；可在引用区说明“文档未提供页码/章节”。
6. **移动端执行恢复提示位置**：恢复提示应避免遮挡输入区和消息列表，采用内联或可折叠布局。
7. **「执行已完成，回复同步待确认」展示**：区分执行终态与助手消息同步状态，明确“可查询执行结果”与“回复尚未核对”的差异。
8. **「已恢复回答」提示位置与可读性**：恢复结果应贴近对应消息展示，避免只靠 Toast 或页面顶部提示。
9. **页面视觉一致性**：统一知识库、助手、订单和概览的间距、字号、状态色、空态、加载态和错误态。

本轮只整理清单，不开展 UI 重构。

## I. 是否具备进入 V1 Final 的条件

**具备。**

条件与边界：

- 前端类型检查、生产构建、SSE 单测和 Playwright 全量回归均通过，当前基线稳定。
- V1 联调未发现阻塞缺陷。当时记录的 Runtime 保护残留已于 2026-12-11 独立关闭。
- Integration 02 仍为 `PARTIAL`，不得改写为 `PASS`；Integration 03 Stage B 的专项通过不得扩大为 Phase 10 生产准入。
- Phase 11 Stage 3 仍 `OPEN`，Phase 10 生产启用仍 `NOT_READY`。
- 可以进入 V1 Final 的 UI 与产品体验优化；不启动实际部署、Docker/ARM64 或生产切换。
- 后续若修改 Java/Python 业务代码，须按对应模块专项测试和必要关联回归重新建立证据。
