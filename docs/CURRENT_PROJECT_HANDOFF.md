# ShopPilot AI 当前交接

**V1.1.0 处于稳定维护期。** 文档更新于 2026-12-13（Asia/Shanghai）。下方运行信息来自 2026-12-12 的 [V1.1.0 发布报告](V1_1_0_RELEASE_REPORT.md)，本次仅核对本地仓库，未重新连接生产环境。

[开发规则](../AGENTS.md) · [项目入口](../README.md) · [测试指南](TESTING.md) · [下一步](#下一步)

## 版本与制品

用 `git status --short --branch` 和 `git log -1 --oneline` 获取当前工作区和 HEAD。下表记录发布时各服务使用的提交，后续文档提交不改变已部署制品。

| 项目 | 当前检查点 |
| --- | --- |
| 上次完整验收版本 | V1 Limited Release，基线 `5fbc533455b1e5b6ae5544ac0415839fd99ef9f9` |
| V1.1.0 本地标签 | `v1.1.0` 指向发布报告提交 `cd6f2fb`，可用 `git rev-parse 'v1.1.0^{commit}'` 核对。本地另有 `v0.1.0`，未见 `v1.0.0`。远端标签未核验 |
| Vue 前端 dist | `7692affb529238e6002e3465c8d82d6f2f565eda` |
| Java 后端 JAR | `137b09ed4253a26de1eb342ece68d188113242db` |
| Python Agent | `5a6d4802ff0b14b3573aeb8ae1a807a8ba103216` |

## 默认值与上次发布配置

| 能力 | 仓库默认值 | V1.1.0 发布记录 |
| --- | --- | --- |
| Agent 执行 | Java Runtime 关闭，Worker 为 `mock`，Python 语义模式为 `rules` | 真实工具调用已验证，聊天使用 DeepSeek `deepseek-flash`，Thinking 关闭 |
| 对话快速路径与商品、订单只读工具 | `J01_FAST_PATH_ENABLED=false`，`execution.agent.catalog-tools.enabled=false` | 两项均开启 |
| 语义计划与多轮历史 | `SEMANTIC_PLAN_MODE=legacy`，`J01_CONTEXT_ENABLED=false` | 保持 legacy，Typed v3 与多轮历史关闭 |
| 知识库 | Java 索引、检索、问答关闭，Python 知识问答关闭 | 已验证带“知识库：”前缀的稠密检索问答，千问 `text-embedding-v4`，1024 维 |
| 混合检索与重排 | 均关闭 | 均关闭 |

默认值依据 [Java 配置](../backend-java/src/main/resources/application.properties)、[Python 模式](../agent-python/app/core/settings.py)、[Agent 启动](../agent-python/app/main.py) 和 [知识服务](../agent-python/app/knowledge/http.py)。发布配置变更顺序见 [增量发布手册](V1_1_INCREMENTAL_RELEASE_RUNBOOK.md)。

## 验收边界

- **V1.1.0 已验收范围**包括双角色登录、执行详情的工具名称、销售及商品订单查询、知识库原文与改写问答、无证据拒答。收尾补丁的订单口语验证为零付费路由检查。系统管理员对六个商家接口的公网直接请求未实发，详见发布报告。
- **Phase 10 生产启用仍为 `NOT_READY`**。[工程验收](PHASE10_BATCH05.md#apifox-手工验收收尾) 已关闭。有限发布的问答复验只覆盖上述范围，全真实 Provider 联合链路、检索质量、出站及索引切换继续按 [Phase 10 计划](PHASE10_RAG_PLAN.md) 跟踪。
- **Phase 11 Stage 3 真实 Qwen 语义验收仍为 `OPEN`**。[Batch 03 离线验收](PHASE11_BATCH03.md) 和 Batch 04-d 可信历史、有限销售上下文与澄清联验已完成。[阶段交接](PHASE11_HANDOFF.md) 第 11.3 节记录了 Typed v3 离线验收和 M2 非生产集成。真实语义、盲测和生产路径切换待独立授权。
- [Phase 11 计划](PHASE11_AGENT_PLAN.md) 继续跟踪 Phase 09 自然语言质量与 Provider 生命周期，以及无前缀知识问答、意图路由、主动澄清和多轮上下文。相关设计见 [语义决策层重设计](PHASE11_SEMANTIC_REDESIGN.md)。

## 下一步

1. 开发流程重构四批次（Batch 01–04）已通过 PR `#1` 合并至 `main`（合并提交 `f635e17cd3daf1dd4378f927517d08be52d529a5`，临时分支 `codex/development-workflow-ci` 已清理）。日常检查运行 `pwsh -NoProfile -File ./scripts/check.ps1`。业务实现、默认开关和生产发布环境均未变更。
2. 后续独立维护建议（不在四批次范围内）：
   - 修复合入 `main` 后全量 `Offline` 远端 CI（Run `49076038378`）暴露的干净 Runner 缺口：① `agent-python/tests/test_phase11_stage3_second_batch.py::test_legacy_59_and_second_batch_balances_are_independent` 依赖被 `.gitignore` 忽略的本机 `runtime-data/` Stage 3 第一批账本；② 收紧 `scripts/check.ps1` 第 151 行诊断正则（避免 `HH:MM:` 日志时间戳占满前 8 行）并定位远端 Java 1 项失败；待 `Offline` 远端全绿后再评估是否启用分支保护。
   - 修复既有前端测试竞态：`frontend/tests/v1-ux.spec.ts` 第 8 行 `signIn()` 的 `waitForURL('**' + target)` 会误匹配 `/login?redirect=/overview` 导致订单展示用例在并发压测下偶发退回登录页。
   - 独立安排修复 Batch 03 暴露的 6 项已知路由缺陷与确认 `K06`/`K07` 证据策略。

## 开发流程 Batch 04 验证范围与 PR #1 收口记录

2026-12-13 已完成四批次 9 文件差异审查（业务源代码 0 修改、敏感信息扫描 0 命中）、本地 Browser 复验及 GitHub Actions 远端 CI 验收，并将 PR `#1` 正常合并至 `main`（合并提交 `f635e17cd3daf1dd4378f927517d08be52d529a5`，未 Force Push、未建 Tag）。

| 远端运行 / 本地对照 | 提交 | 事件与套件 | 结果与核心证据 |
| --- | --- | --- | --- |
| 本地 Quick + Contracts（`c1999bf`） | `c1999bf` | 本地复验 | Quick：Python `217 passed, 6 known, 2 observed`（原生 `219 passed, 6 xfailed`）、Java `36 passed`、Unit `12 passed`；Contracts：Python `111 passed`、Java `14 passed` |
| 本地 Browser（完整 + 3x 压测） | `c2c9593` | `npm run test:e2e` | 完整 8 个 spec 共 `103/103 passed`（20.0s）；对 `v1-ux.spec.ts` + `commerce.spec.ts` 3 倍压测 `61 passed, 2 failed`，复现并定位 `v1-ux.spec.ts:8` `waitForURL` 误匹配 `/login?redirect=/overview` 测试竞态（保留 `runtime-data/local-check/playwright/` 上下文） |
| GitHub Actions Run [`49074185518`](https://github.com/luffy-111/shop-pilot-ai/actions/runs/49074185518) | `100ee12` | `pull_request`（`Quick` + `Contracts`） | **PASS**（2m 2s，全部 10 步 `success`）：Quick Python `217 passed, 6 known, 2 observed`、Java `36`、Unit `12`；Contracts Python `111`、Java `14` |
| GitHub Actions Run [`49074413762`](https://github.com/luffy-111/shop-pilot-ai/actions/runs/49074413762) | `c2c9593` | `pull_request`（受控失败探针） | **FAIL（符合预期）**（2m 18s）：步骤 1–9 依赖准备全 `success`，步骤 10 准确定位 `FAILED tests/test_v1_1_decision_cases.py::test_ci_failure_probe`（`Python FAIL 1 failed`，Contracts 仍正常跑完全绿） |
| GitHub Actions Run [`49075410882`](https://github.com/luffy-111/shop-pilot-ai/actions/runs/49075410882) | `c1999bf` | `pull_request`（移除探针后复跑） | **PASS（最终全绿）**（2m 16s，全部 10 步 `success`）：Quick 与 Contracts 计数、6 项 `KNOWN` 与 2 项 `OBSERVE` 与本地逐项一致 |
| GitHub Actions Run [`49076038378`](https://github.com/luffy-111/shop-pilot-ai/actions/runs/49076038378) | `f635e17` | `push` 到 `main`（全量 `Offline`） | **FAIL（待后续独立修复）**（5m 9s）：依赖准备全 `success`，PythonTCP `15 passed`、Unit `12 passed`、Build `PASS`；Python 1 项失败（`test_legacy_59_and_second_batch_balances_are_independent` 依赖本机忽略目录 `runtime-data/`），Java 1 项失败（`check.ps1:151` 匹配 `06:22:` 时间戳遮挡具体类名） |

注：上述结果保持所有既有 6 项 `KNOWN` 与 2 项 `OBSERVE` 原样展示，未隐藏任何已知问题；分支保护规则待合入后 `Offline` 远端全绿后再由负责人评估启用。

## 开发流程 Batch 03 离线诊断

[案例集](../agent-python/tests/fixtures/v1_1_decision_cases.json) 包含 13 条路由问法、7 份合成知识片段。路由各跑快速路径开、关两种配置，知识片段各比较两种问法。另有一项数据完整性检查。[测试实现](../agent-python/tests/test_v1_1_decision_cases.py) 使用本地替身，不计入真实模型语义验收。

| 编号 | 2026-12-13 观察 | 处理 |
| --- | --- | --- |
| R01-on、R03-on | 查询已取消订单、已下架商品时，快速路径误判成写操作。关闭后可按状态正确派发 | 已知失败 2 项 |
| R06-on、R06-off | “查一下订单”在两种配置下均未进入订单目录规划 | 已知失败 2 项 |
| R09-on、R10-on | “你能帮我做什么”和“你可以帮我做什么”未命中零模型能力回复 | 已知失败 2 项 |
| K06 | 同段七天与十天冲突。普通问法入选完整片段，加“本店”后无片段 | 仅观察，策略待确认 |
| K07 | 例外条款位于 512 字节之后。普通问法入选截断片段，遗漏例外条款，加“本店”后无片段 | 仅观察，策略待确认 |

以上 6 项已知失败对应 5 条问法，均无业务派发。K06、K07 观察的是模型选择前的证据筛选。若已知失败变成其他错误、发生意外派发或恢复正确行为，须查看定向结果并复核。

本轮定向检查计 26 项通过、6 项已知失败、2 项观察。下列结果包含重叠用例，独立记录。

| 套件 | 2026-12-13 本地实测 | 耗时 |
| --- | --- | --- |
| Quick | 两项 Git 检查、Python 217 项、Java 36 项、前端 12 项通过。另列 6 项已知失败和 2 项观察 | 41.62 秒 |
| Offline | Python 普通 5,138 项、TCP 15 项、Java 2,495 项、前端单测 12 项和构建通过。另列 6 项已知失败和 2 项观察 | 230.33 秒 |
| Contracts | Python 111 项、Java 14 项通过 | 26.23 秒 |

在临时进程中分别模拟额外派发、错误码变化、已知问题恢复、未登记的预期失败、跳过和完整原文丢失，检查步骤均判为失败。未重跑 Browser，未连接真实业务服务、调用付费模型或修改冻结评测集。

## 开发流程 Batch 02 本地验证

2026-12-13 在 Windows 本地使用 PowerShell 7、JDK 17、Python 3.11 和 Node 24。以下为独立套件结果，存在用例重叠，不累计为唯一测试数。

| 套件 | 本地验证结果 |
| --- | --- |
| Quick | 在 `docs/` 连续运行三次均通过，32.79、30.49、42.68 秒，中位数 32.79 秒。每次 Python 191、Java 36、前端 12 项，另有两项 Git 空白检查 |
| Contracts | Python 111、Java 14 项通过 |
| Offline | Python 普通 5,112、独立 TCP 15、Java 2,495、前端单测 12 项通过，前端构建通过 |
| Browser | 本地 Playwright Mock 103 项通过 |

临时隔离夹具验证了缺依赖返回 2，断言失败、空测试集、跳过以及模拟非回环访问返回 1。真实集成、真实模型和部署未运行。上述结果不改变 Phase 10、Phase 11 的验收状态。

## 上次发布的运维记录

以下资源仅用于定位发布与回滚证据，禁止用作开发测试目标。

| 项目 | 2026-12-12 记录 |
| --- | --- |
| OCI 主仓库与运行制品 | `/opt/shoppilot` 保留 V1（`5fbc533`），`/opt/shoppilot-v11-7692aff/repo` 保留原 V1.1.0（`7692aff`），`/opt/shoppilot-v11-137b09e/repo` 运行 Java Backend，`/opt/shoppilot-v11-5a6d480/repo` 运行 Python Agent；六项 Native 服务全部 `active` |
| 数据边界 | MySQL `shop_pilot_v1_release`、Redis DB 14、Qdrant `shoppilot_knowledge_release_v1`、原件 `/var/lib/shoppilot/knowledge-release-v1` |
| 生产配置 | `/etc/shoppilot/shoppilot-release-v1.env` 叠加在 `/etc/shoppilot/shoppilot-native.env` 之后（哈希未变动） |
| 最终收尾复验 | Qwen Embedding `1/1`、DeepSeek Chat `2/2`（输入 527 / 输出 62 Token，0 自动重试） |

执行记录索引：Execution 11/13/14/15/18/19/21 核对 `tool_names` 与前端展示，Execution 25 复验 Markdown 空行及 CRLF 兼容修复后的中文改写与引用。

发布时保留了 `/var/backups/shoppilot-release-gate/v1.1.0-pre-20261212T094103Z-7d57eb5c`、`/var/backups/shoppilot-release-gate/v1.1.0-repair-pre-20261212T110431Z`、`/var/backups/shoppilot-release-gate/v1.1.0-py-patch-pre-20261212T114346Z` 及全部 Docker 回滚资产（8 容器 / 9 数据卷）。详情见 [V1.1.0 发布报告](V1_1_0_RELEASE_REPORT.md) 与 [V1.1.0 修复报告](V1_1_0_REPAIR_REPORT.md)。
