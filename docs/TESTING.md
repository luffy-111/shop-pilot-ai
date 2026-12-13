# ShopPilot AI 测试指南

从 [项目入口](../README.md) 了解服务关系，从 [当前交接](CURRENT_PROJECT_HANDOFF.md) 查看验收进度。日常验证优先使用 [统一检查脚本](../scripts/check.ps1)。下文同时保留分模块的原生命令，方便定位失败。

## 一键检查

在 Windows 上准备 PowerShell 7 和 [本地依赖](#本地依赖)，从仓库根目录按需选一条命令。脚本以自身位置定位项目，不修改调用者的环境变量。

```powershell
# Quick，日常检查
pwsh -NoProfile -File ./scripts/check.ps1

# 只检查 Java 与 Python 的共享契约
pwsh -NoProfile -File ./scripts/check.ps1 -Suite Contracts

# 完整普通回归，包含契约用例
pwsh -NoProfile -File ./scripts/check.ps1 -Suite Offline

# 独立的前端 Mock 浏览器回归
pwsh -NoProfile -File ./scripts/check.ps1 -Suite Browser
```

| 套件 | 执行内容 | 范围说明 |
| --- | --- | --- |
| Quick | 工作区与暂存区的 Git 空白检查、Python 七组专项、Java 两个定向类、前端单测 | 含 [Agent 决策回归](#agent-决策回归)。Git 差异不含未跟踪文件，新增文件另查 |
| Contracts | Python 三个测试文件、Java 两个测试类 | 共享快速路径和 Typed 计划向量，不需要 Node |
| Offline | pytest 普通全量、单独进程的 J01 TCP、Maven 普通测试、前端单测和构建 | 覆盖已有契约测试，不重复累加。构建写入 `runtime-data/local-check/dist/`，保留 `frontend/dist/` |
| Browser | Playwright 启动本地 Mock，运行浏览器测试 | 仅需前端依赖、浏览器及空闲的 4175 端口。结果写入 `runtime-data/local-check/playwright/` |

**如何判断结果**：每项执行前打印命令，结束时列出状态、原始子进程退出码、耗时与测试摘要。在 PowerShell 中紧接着读 `$LASTEXITCODE` 获取套件退出码。

| 退出码 | 处理方式 |
| --- | --- |
| `0` | 所选检查通过。可能仍有单列的 `KNOWN` 已知缺陷和 `OBSERVE` 待决策略。未选 Browser 时显示 `OUT_OF_SCOPE` |
| `1` | 检查失败，包括没有测试、缺少有效摘要、跳过、未登记的预期失败或已知缺陷意外恢复。查看失败步骤和诊断信息，复核后重跑同一套件 |
| `2` | 环境阻塞，例如缺少虚拟环境、离线依赖、浏览器或端口被占用。预检失败时整个套件标为 `NOT_RUN` |

运行中的独立步骤即使前一项失败也继续执行。若同时发生失败与环境阻塞，套件返回 `1`。只读取本轮进程输出。人工排查时先核对失败命令与运行目录，再决定是否需要单独运行下方原生命令。

**离线边界**：脚本只向子进程传递必要的系统和工具环境变量，排除业务凭据、真实评测开关及额外启动参数。Maven 使用离线缓存，npm 以离线模式运行。pytest 主进程用 Python 审计钩子检查连接和地址解析，发现非回环目标即报错。此检查不覆盖所有子进程、原生扩展、JVM 和浏览器。运行环境仍应限制外网访问，Java 使用 unit 配置，前端使用 Mock。下方直接运行的原生命令不附带脚本的环境隔离和审计钩子。

## 先选验证范围

| 本次改动 | 建议检查 |
| --- | --- |
| 文档、开发规则 | [根目录差异与链接](#文档检查) |
| 商品、订单路由或知识问答 | [Python 专项](#python-专项)，补充本次问题的正例和反例 |
| 快速路径、语义计划、工具契约 | [跨语言契约](#跨语言契约)，再验证受影响的 Java 和 Python 模块 |
| Java 服务或 Python 编排 | [普通回归](#普通回归)，需要数据库或真实服务时另看 [授权边界](#授权边界) |
| 前端逻辑或页面交互 | [前端检查](#前端检查)，交互变化另跑 Mock 浏览器回归 |

## GitHub Actions 离线检查

[工作流定义](../.github/workflows/offline.yml) 使用 Windows 2025 和 PowerShell 7，作业名为 `Windows offline checks`。工作流文件及其依赖的脚本、测试和案例集须随同一次交付进入仓库。实际远端验收进度见 [当前交接](CURRENT_PROJECT_HANDOFF.md)。

| 事件 | 检查范围 | 套件 |
| --- | --- | --- |
| 拉取请求 | 目标分支基线与检出的合并结果比较 | Quick |
| 拉取请求涉及契约或两端实现 | `docs/contracts/`、`docs/API.md`、`agent-python/app/`、`agent-python/tests/`、`backend-java/src/` 或 `scripts/check.ps1` 发生变化 | Quick 和 Contracts |
| 推送到 main | 推送前提交与本次 HEAD 比较 | Offline |
| 手动运行 | HEAD 与第一父提交比较 | Offline |

首次推送没有旧分支提交时也使用第一父提交。无法取得基线时任务失败。提交范围检查忽略 CRLF 本身，仍检查行尾空格。契约路径按较宽的目录匹配，删除和重命名也纳入判断。Browser 保留本地独立执行。

### 依赖与数据边界

- 仅授予 `contents: read`，检出后不保留 Git 凭据。工作流不使用仓库业务密钥，不连接专用集成环境，不执行部署、数据库迁移、真实评测或生产开关切换。
- 准备阶段按 `agent-python/uv.lock`、`backend-java/pom.xml` 和 `frontend/package-lock.json` 关联缓存。Python 3.11 虚拟环境先于 Java 测试创建，前端使用 Node 24 和 `npm ci`。
- Maven 使用 JDK 17。先跳过测试准备编译依赖，再显式准备 Surefire 的 JUnit Platform 提供程序和 JUnit 启动器。调整 Boot 或测试依赖时，对照实际 POM 同步核对工作流中的预热版本。已预热的缓存不能替代冷启动验收。
- 测试阶段复用 `scripts/check.ps1` 的离线参数和子进程环境。依赖安装允许访问包源，普通检查不自动联网补包。现有网络限制范围见上文，未配置操作系统级全局断网。
- 只在作业摘要中显示套件退出码、各端检查结果、耗时以及 `KNOWN`、`OBSERVE` 条目。不上传测试原始文件、运行目录或构建产物。任一所选套件非零退出都使作业失败，Quick 失败后仍收集 Contracts 结果。

### 首次远端验收

1. 获得推送授权后，确认工作流、脚本、测试文件和 JSON 夹具均在待验收提交中。先检查非生产拉取请求的触发范围及冷缓存依赖准备。
2. 用日志中的检出 SHA 核对本地版本，运行同一套件，对比各端结果、已知失败和观察项。单独记录远端运行链接与结果。
3. 在临时验证分支用可撤销的测试断言失败验证作业能正确失败，再恢复并复跑。合入 main 或手动运行后核对 Offline。是否启用分支保护由负责人另行决定。

## 文档检查

在仓库根目录执行以下只读命令。

```powershell
git status --short --branch
git diff --check
git diff --cached --check
git diff HEAD --stat
```

另查 `??` 标记的新文件，普通 Git 差异不会包含它们。逐个核对相对链接与标题锚点，检查示例命令对应的脚本、目录与配置。改动开发入口时，按 [AGENTS](../AGENTS.md) → [README](../README.md) → [当前交接](CURRENT_PROJECT_HANDOFF.md) 阅读，确认能区分代码默认值、发布制品和未验收项。

## 本地依赖

首次准备可能需要联网。依赖齐全时直接执行下方检查。日常验证用干净的终端，不加载生产或集成环境变量，不传真实服务密钥、付费评测开关或额外 Maven profile。离线测试允许本机回环通信。

| 目录 | 前置条件与准备 |
| --- | --- |
| `agent-python/` | Python 3.11 和 uv。按 [uv.lock](../agent-python/uv.lock) 运行 `uv sync --locked`，确认 `.\.venv\Scripts\python.exe --version` |
| `backend-java/` | JDK 17 和 Maven。用 `mvn -version` 检查 JVM。离线命令需要本地已有依赖及插件缓存，缓存缺失时在允许下载依赖的环境单独运行 `mvn -B -ntp -DskipTests test` 预热，再重跑离线套件 |
| `frontend/` | Node 版本满足 [package.json](../frontend/package.json) 的 `engines.node`，首次按锁文件运行 `npm ci`。浏览器回归还需准备 Chromium，见 [前端验证](../frontend/README.md#验证) |

Java 全量测试前先准备 Python 虚拟环境。[Phase11Stage3OfflineTests](../backend-java/src/test/java/com/shoppilot/backend/persistence/Phase11Stage3OfflineTests.java) 会启动它，[ApplicationShutdownProcessTests](../backend-java/src/test/java/com/shoppilot/backend/config/ApplicationShutdownProcessTests.java) 直接使用 `java.exe`。其他操作系统的兼容性需单独验证。

## Python 专项

在 `agent-python/` 用模型和接口替身验证 V1.1 的路由、工具、知识证据与 J01 入口。以下七组可独立于全量测试运行。

```powershell
.\.venv\Scripts\python.exe -B -m pytest -q -rfEx -p no:cacheprovider `
  tests/test_knowledge_answering.py tests/test_knowledge_retrieval.py `
  tests/test_v1_1_batch02_catalog_tools.py tests/test_v1_1_provider_adapter_and_catalog_repair.py `
  tests/test_v1_1_fast_path_and_errors.py tests/test_j01.py tests/test_v1_1_decision_cases.py
```

## Agent 决策回归

[合成案例](../agent-python/tests/fixtures/v1_1_decision_cases.json) 与 [参数化测试](../agent-python/tests/test_v1_1_decision_cases.py) 随 Quick 和 Offline 运行。单独排查时，在 `agent-python/` 使用以下命令。增加 `-k R06` 可只看“查一下订单”在两个开关值下的结果。

```powershell
.\.venv\Scripts\python.exe -B -m pytest -q -rfEx -p no:cacheprovider tests/test_v1_1_decision_cases.py
```

| 编号 | 验证对象 | 判定方法 |
| --- | --- | --- |
| R01～R04、R13 | 已取消、已下架、已付款的只读查询与实际写请求 | 分别验证 CANCELLED、OFF_SHELF、PAID 筛选参数。取消订单和下架商品须拒绝且业务派发为零 |
| R05～R07、R11、R12 | 订单口语、列表与昨天的付款订单数 | 核对 list_orders 的分页、get_sales_summary 的上海自然日区间、实际请求和终帧工具记录 |
| R08～R10 | 三种能力问法 | 开启快速路径应为 CAPABILITY、零模型、零派发。关闭时只验证回落路径与零派发 |
| K01～K05 | 同一已核验片段，两种问法 | LF、CRLF、空行均应保留整段原文及例外条款。无关配送文档不应入选 |
| K06、K07 | 冲突期限和位于 512 字节之后的例外条款 | 只观察引用是否完整，拒答策略待确认 |

**路由范围**：13 条问法各跑 `on` 和 `off`。使用现有 J01 模拟链路，P01 读取上下文单独核对，业务派发数只计其后的请求。销售场景按既有夹具的 2026-12-12 服务器时间计算。旧版语义协议收到非统计问题时，替身固定返回不支持，以便观察路由选择。该回复不能预测真实模型输出。

**如何阅读结果**

- `passed` 计入常规断言和数据集完整性检查。原生 pytest 会将两项观察的来源检查计入通过数，统一脚本将这两项移到 `observed`。
- `KNOWN` 逐项显示已复现的编号、开关与原因。只有错误事件、终帧、错误码、领域消息、模型调用阶段及零派发记录均吻合时，测试才执行 `pytest.xfail`。检查脚本核对用例路径、编号、原因和总数，其他预期失败仍会阻断。一个问法在两种开关下复现会记两次。
- `OBSERVE` 对比“退货规则是什么？”（`literal`）和“本店退货规则是什么？”（`shop`）。`full`、`partial`、`none` 分别表示完整入选、部分入选和未入选。直接调用 `bounded_quotes`，不经过向量检索、模型选引或 Java Finish。即使策略未定，来源不符或引用脱离原文仍会失败。

**维护方法**：新增案例使用唯一编号。若某个已知问题已符合正确预期，测试会提示复核。确认后保留业务断言和输入，移除测试 `KNOWN` 与检查脚本中对应的豁免，再跑 Quick 和 Offline。证据策略明确后再将观察项改成确定性断言，并同步调整脚本的观察项核对。不要修改历史冻结向量来适配新结果。

## 跨语言契约

先在 `agent-python/` 运行以下命令。

```powershell
.\.venv\Scripts\python.exe -B -m pytest -q -p no:cacheprovider `
  tests/test_v1_1_fast_path_and_errors.py tests/test_phase11_typed_plan.py tests/test_phase11_typed_19_scenarios.py
```

再在 `backend-java/` 运行对应的 Java 测试。

```powershell
mvn -B -ntp -o "-Dtest=V11FastPathAndErrorContractTests,TypedPlanVectorTests" test
```

两端读取同一份[快速路径向量](contracts/v1_1_fast_path_vectors.json)和 [Typed 语义计划向量](contracts/phase11_typed_plan_vectors.json)。任一端失败都应定位输入、预期和实际输出。不要为让测试通过直接修改冻结向量。上述用例只覆盖相应契约，工具权限、参数、执行回执等仍需各自的专项验证。

## 普通回归

**Python** 在 `agent-python/` 分两次运行。第二条单独启动 [J01 TCP 测试](../agent-python/tests/test_j01_tcp.py)，需要允许进程绑定本机回环随机端口。分别记录两次结果。

```powershell
.\.venv\Scripts\python.exe -B -m pytest -q -p no:cacheprovider --ignore=tests/test_j01_tcp.py
.\.venv\Scripts\python.exe -B -m pytest -q -p no:cacheprovider tests/test_j01_tcp.py
```

**Java** 在 `backend-java/` 按需选择定向检查或全部普通测试。

```powershell
# 快速路径与执行详情
mvn -B -ntp -o "-Dtest=V11FastPathAndErrorContractTests,AgentExecutionStatusControllerTests" test

# 全部普通测试
mvn -B -ntp -o '-Daether.syncContext.named.factory=rwlock-local' `
  '-DargLine=-Djdk.httpclient.disableRetryConnect=true -Djdk.httpclient.enableAllMethodRetry=false' test
```

[AgentClientConfigTests](../backend-java/src/test/java/com/shoppilot/backend/config/AgentClientConfigTests.java) 会检查测试 JVM 启动参数。脚本沿用 [V1.1.0 修复验收](V1_1_0_REPAIR_REPORT.md) 的 HTTP 重试设置，并要求 Surefire 有实际测试可执行。

[pom.xml](../backend-java/pom.xml) 的 Surefire 使用 `unit`。不启用集成 profile。Maven 的 `-o` 只限制依赖解析，测试进程的网络隔离需另行核对。报告位于 `backend-java/target/surefire-reports/`，只统计本轮产生的结果。避免使用 `clean` 清除 target 下已有的验收归档。

## 前端检查

在 `frontend/` 运行单测与构建。构建已包含类型检查。

```powershell
npm run test:unit
npm run build
```

浏览器回归独立执行 `npm run test:e2e`。[测试启动器](../frontend/tests/setup.ts) 自动启动 Vite Mock，[Playwright 配置](../frontend/playwright.config.ts) 指向 `127.0.0.1:4175`。先确认端口空闲。不要把 Mock 结果计为真实 Java 接口或公网验收。

## 授权边界

- **真实集成**需要明确的目标与授权。`integration`、`auth-integration`、`business-integration` 均不属于普通回归。按 [Java 测试说明](../backend-java/README.md) 和 [V004 测试库记录](V004_BATCH02_B2_MIGRATION.md) 核对所选测试类、库名、版本、UTC、隔离与清理范围。真实认证写入仅限 `shop_pilot_auth_test` 和 Redis DB 15。禁止向 `shop_pilot` 或生产库写测试数据，禁止清空 Redis。
- **真实检索和模型**需先明确目标集合、商家隔离、出站内容、预算和停止条件。真实聊天、Embedding、重排、知识正文出站、语义验收与盲测遵循 [开发规则](../AGENTS.md) 的独立授权要求。不得复用历史授权或剩余额度。
- **验收记录**写明提交与工作区差异、目录、命令、退出码、通过、失败、跳过、未运行项和阻塞原因。定向与全量重叠的用例不累计。缺依赖、未收集到测试、未运行真实服务均应如实标明。
