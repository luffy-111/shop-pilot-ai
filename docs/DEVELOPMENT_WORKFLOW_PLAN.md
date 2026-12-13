# ShopPilot AI 开发流程重构实施方案

**批次 01–04（PR `#1`，`f635e17`）与 Offline CI 干净 Runner 修复（PR `#2`，`4235ca9`）已全部闭环并经 `main` 完整 `Offline` CI 验证通过，完整记录见[当前交接](CURRENT_PROJECT_HANDOFF.md#开发流程-batch-04-与-pr-1--pr-2-收口记录)。**

编写日期为 2026-12-13。评审基线为本地 `main` 的 `cd6f2fb`。下文保留原始方案与验收标准，实际命令和 CI 行为见[测试指南](TESTING.md)。

## 1. 目标与边界

希望下次修复一个问题时，开发者和 AI 能从同一处确认当前版本，用一个命令复现回归，并从结果中看出哪些检查通过、哪些未运行。第一轮以本地 Windows 开发环境为主，沿用已有工具和测试框架。

| 目标 | 验收方法 |
| --- | --- |
| 新会话能找到当前状态 | 只读 AGENTS、README 和当前交接，能说清已发布版本、各端制品、关闭的能力、未完成的验收和本次任务边界 |
| 日常反馈快 | 依赖已就绪后，一条命令覆盖三端核心检查。连续运行三次记录耗时，先以热缓存中位数 2 分钟内为目标，超时单独分析 |
| 回归结果可信 | 完整离线入口逐项报告退出码、耗时、失败、跳过和未运行项。人为制造一次缺依赖和一次测试失败，均不能得到绿色结果 |
| 本地与 CI 一致 | 两边使用同一脚本和用例清单。相同提交下对比测试集合及结果，记录环境差异 |
| 功能行为保持不变 | 实施批次只允许文档、开发脚本、测试夹具、测试代码和 CI 文件发生变化。对比实施前后业务目录、构建配置及锁文件，差异应为空 |

**明确排除**：不修改 Java、Python、Vue 业务实现，不升级依赖，不改数据库、提示词、生产开关、模型调用次数、路由或引用规则。不开通真实模型，不运行数据库集成，不部署、不创建版本标签。现有发布和验收结论保持原样。

## 2. 当前依据

| 仓库事实 | 对实施的影响 |
| --- | --- |
| [当前交接](CURRENT_PROJECT_HANDOFF.md) 与 [V1.1.0 发布报告](V1_1_0_RELEASE_REPORT.md) 已记录稳定维护期，根目录入口仍包含早期状态 | 统一当前状态入口，保留历史记录。仓库 HEAD、发布制品和代码默认值分列 |
| [Java 构建配置](../backend-java/pom.xml) 默认 Surefire 使用 unit，另有三个集成 profile | 日常离线任务只运行普通测试，不向脚本开放任意 Maven 参数 |
| [进程退出测试](../backend-java/src/test/java/com/shoppilot/backend/config/ApplicationShutdownProcessTests.java) 指定 java.exe，[离线语义测试](../backend-java/src/test/java/com/shoppilot/backend/persistence/Phase11Stage3OfflineTests.java) 启动 Python 虚拟环境 | 首版 CI 选 Windows，先准备 Python 环境再执行 Java 全量。暂不承诺 Linux 兼容 |
| [Python 普通测试说明](../agent-python/README.md) 单独列出 J01 TCP 测试，[前端测试启动器](../frontend/tests/setup.ts) 使用本地 Mock 服务 | TCP 独立进程运行。浏览器回归单列，需要本地 4175 端口和可用浏览器 |
| [快速路径向量](contracts/v1_1_fast_path_vectors.json) 和 [Typed 计划向量](contracts/phase11_typed_plan_vectors.json) 已由 Java 与 Python 共同读取 | 复用已有契约测试。新增路由案例单独管理，保护冻结向量与历史分数 |

发布状态以仓库记录为依据。本轮方案没有重新核验线上环境。Python 六组专项在前次评审中为 191 项通过，该数字只用于对照，不能替代新一轮实测。

## 3. 日常如何协作

### 开工

1. 读取根目录规则、当前交接和任务直接相关的代码。检查分支、HEAD、已有修改，保留开发者未提交的工作。
2. 用下面五行描述本次变化。小任务直接写在会话或 PR 中，避免每次新增一篇报告。

~~~text
目标       商家可以查询已取消订单
允许范围   本轮仅记录复现样例，不修改生产逻辑
验收       只读查询应选择 list_orders 和 CANCELLED，取消订单写请求应零派发
验证       离线模型与模拟 Java 接口，快速路径开关分别执行
排除       不连接真实服务，不改变权限、回执和业务实现
~~~

### 实施与交付

先用样例证明问题，再进行获准范围内的最小修改。修复需同时验证正常输入、反例和相邻能力。检查最终差异是否越界，再汇报结果。涉及时间、金额、权限、商家隔离、协议、迁移、模型出站或生产部署时，沿用已有决策和授权边界。

每次交付只需说明变更文件、复现命令、结果、未运行项和剩余风险。只有发布状态或下一步发生变化时才更新当前交接。新的重要架构决策沿用现有 ADR 目录。提交、推送和发布按实际授权执行。

## 4. 分批实施

### 批次 01 · 统一开发入口

**拟修改** [AGENTS.md](../AGENTS.md)、[README.md](../README.md)、[CURRENT_PROJECT_HANDOFF.md](CURRENT_PROJECT_HANDOFF.md)。新增 `docs/TESTING.md`。后续任务集中在当前交接的下一步小节，暂不另建路线图。

- AGENTS 保留长期约束、冻结规范和授权要求。易变的版本、阶段进度和待办只链接到当前交接。核对原规范逐项保留，避免整理时误删安全边界。
- README 首屏提供项目用途、实际架构简图、启动与测试入口、当前交接。将旧的“未部署”等结论标成对应阶段的历史记录。[架构设计](ARCHITECTURE.md) 保持历史版本说明。
- 当前交接分开记录代码默认值、上次实测运行配置、各端制品版本和仍未关闭的验收。保留 Phase 10 生产启用 `NOT_READY`、Phase 11 Stage 3 `OPEN`。避免在每次文档提交中追写自身 SHA。
- TESTING 先收录已存在的可用命令、模块工作目录、前置依赖及授权边界。后续脚本通过验收后才写入正式用法。历史文档原位保留，避免批量搬移破坏链接。

**验收**：检查变更文档中的本地链接和目录，按新会话阅读顺序演练一次。确认可以区分本地 HEAD、已发布制品、未启用功能与待批准事项。只产生上述文档差异。

### 批次 02 · 建立一个本地检查入口

**拟新增** `scripts/check.ps1`，同步更新 `docs/TESTING.md`。首版使用 PowerShell 7 和固定任务清单，减少多个脚本重复维护命令的成本。

以下命令在实施后从仓库根目录运行。

~~~powershell
pwsh -NoProfile -File ./scripts/check.ps1
pwsh -NoProfile -File ./scripts/check.ps1 -Suite Contracts
pwsh -NoProfile -File ./scripts/check.ps1 -Suite Offline
pwsh -NoProfile -File ./scripts/check.ps1 -Suite Browser
~~~

| 层级与入口 | 计划执行内容 | 使用时机 |
| --- | --- | --- |
| L1 · Quick，默认 | Git 差异空白检查、Python 六组专项、Java 两个定向测试类、前端单测 | 日常修改后 |
| L2 · Contracts | Java 与 Python 分别运行快速路径和 Typed 共享向量测试，核对同一份输入 | 涉及跨语言契约时快速定位 |
| L2 · Offline | Python 普通全量和独立 TCP、Java 全部普通测试、前端单测与构建。包含已有契约测试，不重复累加 | 提交代码前、CI |
| L2 · Browser | 已安装浏览器下执行前端 Mock E2E。单独报告结果 | 前端交互变化或发布前 |
| L3 · 隔离集成 | 沿用专用集成流程，不加入上述入口。真实认证写入限已批准的专用 MySQL 测试库和 Redis DB 15 | 涉及存储、事务或跨服务行为且已获授权时 |
| L4 · 真实验收 | 沿用独立授权、预算、停止条件和验收记录 | 真实 Provider 或生产验证获准后 |

**拟复用的测试命令与范围**

| 工作目录 | 执行方式 |
| --- | --- |
| 根目录 | 本地检查 `git diff --check` 和 `git diff --cached --check`；CI 检查提交范围，确保能取得比较基线 |
| agent-python | 用项目 .venv 执行 `python -B -m pytest -q -p no:cacheprovider`。Offline 首轮加 `--ignore=tests/test_j01_tcp.py`，另起进程仅跑该文件 |
| backend-java | Quick 使用 `mvn -B -ntp -o "-Dtest=V11FastPathAndErrorContractTests,AgentExecutionStatusControllerTests" test`。Offline 使用 `mvn -B -ntp -o test` |
| frontend | Quick 使用 `npm run test:unit`。Offline 增加 `npm run build`，已包含类型检查。Browser 使用 `npm run test:e2e` |

Python Quick 固定选择 `tests/` 下的 `test_knowledge_answering.py`、`test_knowledge_retrieval.py`、`test_v1_1_batch02_catalog_tools.py`、`test_v1_1_provider_adapter_and_catalog_repair.py`、`test_v1_1_fast_path_and_errors.py` 和 `test_j01.py`。

Contracts 选择 Java 的 `V11FastPathAndErrorContractTests`、`TypedPlanVectorTests` 和 Python 的 `test_v1_1_fast_path_and_errors.py`、`test_phase11_typed_plan.py`、`test_phase11_typed_19_scenarios.py`。定向运行与全量运行分别记账。

**实现约束**

- 预检 Git、JDK 17、Maven、项目 Python 3.11 虚拟环境及符合 package.json 的 Node。只检查当前套件需要的组件。按脚本位置解析路径，不写死开发者盘符或 Maven 缓存。
- 依赖准备与测试分开。按现有锁文件用 `uv sync --locked`、`npm ci` 准备依赖，单独预热 Maven 缓存。日常检查缺依赖时报告修复方法，不自动联网安装或回退到在线模式。
- 使用隔离的子进程环境，排除真实凭据、外部服务地址、真实评测开关和额外 profile 注入。保留本地回环测试，禁止真实业务服务或模型请求。Maven 的 `-o` 只控制依赖解析，不能证明测试进程无出站。验收时单独核对网络隔离和模拟传输。
- 不调用 `clean`、数据库脚本、授权账本或部署脚本。保留已有 target 内的验收材料。仅读取本轮报告，日志不打印完整环境变量或敏感正文。
- 输出每项检查的状态、耗时和失败命令。整体退出码拟为 `0` 通过、`1` 检查失败、`2` 环境阻塞。必需项未执行、未收集到测试或出现未解释跳过时不能通过。Browser 未选中时标注范围外。

**验收**：依赖就绪后执行 Quick、Contracts、Offline，分别记录耗时与结果。用临时隔离夹具模拟依赖缺失、断言失败和空测试集，验证退出码，不改业务文件。Browser 单独记录通过或阻塞。若基线已有失败，先记录差异，不删除用例或放宽断言。

### 批次 03 · 建立 Agent 路由和证据回归样例

**拟新增** `agent-python/tests/fixtures/v1_1_decision_cases.json`、`agent-python/tests/test_v1_1_decision_cases.py`。同步将该测试文件加入 Quick，更新离线报告和测试说明。复用当前 Fake Provider、HTTP Mock 和知识库测试替身。现有冻结评测集保持不变。

| 场景 | 期望行为或待确认策略 |
| --- | --- |
| 查看已取消的订单 / 帮我取消订单 | 前者查询 CANCELLED，后者拒绝且零派发 |
| 查看已下架商品 / 帮我下架商品 | 前者查询 OFF_SHELF，后者拒绝且零派发 |
| 查订单 / 查一下订单 / 看一下订单 | 目录路由一致，选择 list_orders |
| 你能做什么 / 你能帮我做什么 | 按能力白名单预期走零模型路径。若调整双端契约，另案处理 |
| 订单列表 / 昨天有多少笔付款订单 | 分别选择订单列表和销售统计 |
| 退货规则 / 本店退货规则 | 同一完整原文下核对证据一致性，覆盖 LF、CRLF、空行 |
| 同段七天与十天冲突 / 例外条款位于截断点后 | 保留两种问法的差异证据。建议冲突或限定条件不完整时拒答，业务策略待确认 |

每条案例包含编号、合成输入、开关、预期路由、工具与必要参数、允许的派发数或证据要求。模拟输出只验证程序行为，真实模型语义质量另行验收。

**已知缺陷处理**：符合现有契约的案例进入阻断检查。已复现且预期明确的缺陷保留正确结果断言。仅当案例编号、错误码和派发记录精确符合已知失败时调用 `pytest.xfail` 并写明原因。其他异常正常报错。Quick 与 Offline 显示预期失败明细，单列复现数。若已知问题消失，复核后移除临时分支，保留普通回归测试。策略待确认的案例只记录观察，不给出业务通过结论。

**验收**：同一夹具分别打开和关闭快速路径，核对目标工具、参数与派发数。知识样例核对入选片段及例外条款，验证相近问法差异可复现。常规全量运行与已知缺陷诊断明确分组，报告中不隐去已知缺陷。

### 批次 04 · 接入持续集成

**拟新增** `.github/workflows/offline.yml`。依赖批次 02 已在本地通过，批次 03 的案例分组已经确认。

1. 初版使用 Windows 执行环境和 PowerShell 7。拉取请求运行 Quick，合入 main 后及手动触发运行 Offline。契约变更在拉取请求中加跑 Contracts。Browser 暂保留本地独立执行。
2. 工作流只需要读取仓库。限定依赖准备阶段访问包仓库，按锁文件和 POM 关联缓存。先创建 Python .venv，再执行 Java 测试。不给测试注入真实密钥，不连接开发者局域网或生产服务器。
3. 复用本地脚本，输出各端结果与已知问题摘要。仅保留脱敏测试报告，不上传环境文件、原始知识正文、数据库或历史运行目录。
4. 先验证一个正常提交和一个可控失败样例，再评估是否启用合并保护。创建工作流文件、推送触发和修改仓库保护规则分别记录状态。

**验收**：同一提交本地与 CI 的必需项目一致，故意失败时任务返回失败。若仅完成本地校验，远端执行仍记为 `NOT_RUN`。未获推送授权前不触发远端运行。

## 5. 顺序、投入与回退

| 批次 | 粗估投入 | 独立交付 | 回退范围 |
| --- | --- | --- | --- |
| 01 | 0.5 天 | 当前入口、规则与测试说明 | 仅撤销本批文档差异 |
| 02 | 1 天 | 本地检查脚本和实测记录 | 移除新增入口，继续使用原生命令 |
| 03 | 0.5–1 天 | 样例、离线回归与已知问题清单 | 撤销新增测试与脚本接入点 |
| 04 | 0.5–1 天 | CI 定义和执行证据 | 撤销工作流，本地入口继续可用 |

估计共 2.5–3.5 个工作日，假设现有依赖可用，不含修复既有失败、远端权限等待或线上验收。每批独立评审与验证，按需单独提交。回退只处理本批差异，保留其他工作区修改。

批次 03 暴露的业务缺陷留给独立修复任务，性能优化与语义架构调整也另行评审。
