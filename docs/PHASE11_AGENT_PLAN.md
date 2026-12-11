# Phase 11 自然语言理解与统一 Agent 编排

**状态** `PHASE11_BATCH04_C = CLOSED`（2026-12-03），见 [04-C 第一实施批隔离联验](#04-c-第一实施批隔离联验)。统一入口和内部证据协议见 [Batch 02 交付记录](PHASE11_BATCH02.md)。统一语义接地、双阶段核验及开发集见 [Batch 03 交付记录](PHASE11_BATCH03.md)。负责人已批准 [Batch 04-B-R1 的 D01–D11](PHASE11_BATCH04B_DESIGN.md#11-设计决策登记) 在 04-C 第一实施批内落地，接口见 [API 第 19 节](API.md#19-phase-11-主动澄清与销售统计许可)。V004 测试库和业务库迁移均已关闭，应用兼容性人工冒烟通过，见 [Batch 02-C 最终验收](V004_BATCH02_C_BUSINESS.md#最终验收与关闭)。真实语义质量和盲测仍待独立授权。Phase 10 保持 `ENGINEERING CLOSED`，生产启用保持 `NOT_READY`。

## 继承证据与已知缺口

- **Phase 09 真实语义质量。** Batch 06-B 独立后续运行只启动了 68 条计划中的 8 条，剩余 60 条未运行。真实归档记录严格解码 11/15、意图与指标及日期表达各 7/8、合法批准 3/8、误拒 1/8。冻结准入门槛未通过。原 12 条历史样本与后续 8 条分别保留，金标、评分公式及分母按原归档解释。
- **Provider 生命周期。** 同一次后续运行中，H20 在 INTERPRET 超时，H19 的在途 REVIEW 随全局停止被取消，两者均为 UNCONFIRMED。停止后新增首写为 0。历史 H11 为 UNCONFIRMED、H12 为 PENDING。现有提交 `3110c46` 已包含 TLS 取消和候选兼容性修复及离线回归，真实供应商关闭与语义质量仍待复验。本轮只读核对本机历史归档 `shoppilot-p09p5-b06b-authorized-2bd918ca` 中 `report.json`、`verification.json` 和逐样本 CSV 的 SHA-256，均与留存清单一致。现有申领及历史关闭证据保持原样。
- **Phase 10 自然语言入口。** 已带前缀的知识问答可以返回有据原文。Execution 15 的无前缀「退货规则是什么？」在规则模式下被销售意图门禁拒绝。自动路由、主动澄清、带证据约束的自然语言作答、经营工具与知识协同、多轮上下文尚待设计。见 [Phase 10 APIFox 收尾](PHASE10_BATCH05.md#apifox-手工验收收尾)。

## 后续开发任务

| 顺序 | 任务 | 验收条件 |
|---|---|---|
| 1 | Provider 生命周期与真实语义质量复核 | 分别验收首写前取消、在途取消、超时、REVIEW 联动和 Provider 物理关闭。未确认资源保持所有权并停止新增首写。冻结数据、金标和评分口径获核对后，再单独申请真实评估授权。分版本报告候选解码、意图、指标、日期、批准、误拒及不安全派发 |
| 2 | 无前缀意图识别与统一路由 | 同一入口区分普通问候、知识查询、经营分析、混合任务、歧义和不支持请求。将 Execution 15 的问句纳入无前缀回归，带前缀知识问答继续有效。模型候选只有通过结构化及权限核验后才能参与编排，路由不得替模型扩张指标、日期或租户 |
| 3 | 主动澄清与有证据作答 | 为缺日期、指标冲突或知识目标不明等情形设计有界澄清，并先确认公开协议和持久化语义。未澄清前禁止派发对应业务工具或编造成功事实。知识回答及其引用来自已核验片段，证据不足继续安全返回 |
| 4 | 多轮上下文与经营、知识协同 | 只在可信服务端确认用户、商家和会话归属后读取有界历史。当前请求可明确覆盖历史参数，旧授权、执行票据及旧索引证据不得沿用。验证代词追问、显式范围修改、矛盾上下文、混合任务的分项证据、跨会话及跨商家隔离 |
| 5 | 集成与准入 | 先用离线替身及隔离 HTTP 证明路由、澄清、权限、证据、提交和资源收敛，再按单独授权运行有预算的真实质量验收。原 06-B 归档、样本与申领不改写。Phase 10 的联合 Provider、出站、旧索引切换、共享目录权限和生产容量门禁仍分别跟踪 |

### Batch 04-C 第一实施批

销售额首问缺少时间时，由 Java 在同一事务保存助手消息、澄清和 `CLARIFY_REQUIRED`。显式补答后原子领取澄清，成功提交后才签发 Grant。Python 使用 `p11-context-v1` 读取可信投影。Java 在 P02 统计前持久化并复核单次派发许可，核验权威回执后提交澄清消费、助手消息和不可变快照，再发送公开 SSE。

- 首批业务范围为销售额、`PAID_AT_GROSS` 和昨天、前天补答。补答的新时间表达使用该次 Start 的锚点。等待默认 15 分钟，不续期，无效回答只能在零派发已证实后更新原 ID 的版本。
- V2 提供按执行 ID、客户端请求 ID 和会话当前澄清的只读查询。保留 V1 和旧历史消息接口。完整历史继承、复杂部分回答的后继澄清、未知提交的完整证据核实和断线恢复留待后续。
- 本批代码默认关闭。专用隔离环境已以确定性模型替身验收 Java、Python、MySQL、Redis 及公开 SSE 联合行为。真实语义质量仍需独立评估。

主要实现位于 Java 的 [澄清状态服务](../backend-java/src/main/java/com/shoppilot/backend/context/TurnContextService.java)、[会话状态 Mapper](../backend-java/src/main/java/com/shoppilot/backend/mapper/TurnContextMapper.java)、[许可校验](../backend-java/src/main/java/com/shoppilot/backend/context/ContextSalesPermit.java)、[执行事务](../backend-java/src/main/java/com/shoppilot/backend/service/AgentExecutionService.java)、[统计回执](../backend-java/src/main/java/com/shoppilot/backend/service/SalesSummaryToolService.java) 和 [SSE 写入器](../backend-java/src/main/java/com/shoppilot/backend/controller/ChatSseWriter.java)，以及 Python 的 [可信上下文](../agent-python/app/semantics/trusted_context.py)、[Agent Worker](../agent-python/app/workers/agent_worker.py) 和 [P02 客户端](../agent-python/app/clients/p02_client.py)。

[API 第 19 节](API.md#19-phase-11-主动澄清与销售统计许可) 冻结 V2 请求动作、显式澄清引用、三个归属受限的只读查询和 SSE 终帧。`ANSWER`、`ABANDON` 携带 `clarification_ref.id` 和正整数字符串 `version`。J01/P01 使用 `p11-context-v1`，P02 复核 `attempt_id`、参数摘要和有效期限。公开端延续 V1 历史读取与兼容错误语义。

#### 04-C 第一实施批隔离联验

`Phase11ContextV2HttpIT` 固定使用已应用 V004 的 `shop_pilot_auth_test`、MySQL 8.0.46 和 Redis DB 15。测试通过本机回环调用正式 Java、Python HTTP 入口，仅替换模型响应。四个用例覆盖首轮澄清与补答、版本及三类越权拒绝、并发领取与许可重放、提交前故障及 `UNKNOWN` 回执。用例在终帧前读取数据库，验证 `CLAIMED`、未提交助手消息和静默窗口，再放行提交并核查 `CONSUMED`、成功回执及快照。夹具仅按本次创建的商家、用户和会话清理，并核对测试库基线及 Redis 命名空间。

在能访问专用环境、已加载项目专用测试凭据的 PowerShell 中，从仓库根目录执行以下命令。凭据使用已有 `AUTH_TEST_DB_PASSWORD`、`AUTH_TEST_REDIS_PASSWORD` 和可选的 `AUTH_TEST_REDIS_USERNAME`，Python 使用 `agent-python/.venv`。命令只运行指定联验，不执行迁移。

```powershell
mvn -f backend-java/pom.xml -o -B -ntp -Pauth-integration `
  '-Dit.test=Phase11ContextV2HttpIT' '-Djunit.jupiter.execution.parallel.enabled=false' `
  '-DargLine=-Djdk.httpclient.disableRetryConnect=true -Djdk.httpclient.enableAllMethodRetry=false' `
  test-compile failsafe:integration-test failsafe:verify
```

##### 最终验收证据（2026-12-03，北京时间）

| 验收 | 最新有效结果 | 本地报告 |
| --- | --- | --- |
| Java 普通回归 | 2335 通过，0 失败、0 错误、0 跳过 | `backend-java/target/surefire-reports/TEST-*.xml`，本轮 102 份报告，写入时间 21:29:54 至 21:31:11 |
| Python 全量回归 | 4697 通过，0 失败、0 错误、0 跳过 | `agent-python/.pytest_cache/phase11-batch04c-pytest.xml`，21:51:13 |
| `Phase11ContextV2HttpIT` | 4 通过，0 失败、0 错误、0 跳过 | `backend-java/target/failsafe-reports/TEST-com.shoppilot.backend.persistence.Phase11ContextV2HttpIT.xml`，21:44:53 |
| `AuthRedisIT` | 3 通过，0 失败、0 错误、0 跳过 | `backend-java/target/failsafe-reports/TEST-com.shoppilot.backend.persistence.AuthRedisIT.xml`，21:46:52 |

两项 Failsafe 用例使用各自的类级 XML。MySQL 8.0.46 专用库 `shop_pilot_auth_test` 在每个联合用例前通过 V004 结构检查。最终测试源码及编译产物均使用 `SELECT tool_status FROM agent_tool_receipt WHERE execution_id=?`，四项有效结果来自该修复之后。

| 真实联验证据 | 核验结果 |
| --- | --- |
| 两轮澄清及提交顺序，测试执行 `4644` | 提交闸口前核对 `CLAIMED`、执行 `RUNNING`、助手消息为空，公开流未发出 `delta` 或 `done`。放行提交后收到唯一 `SUCCEEDED / ANSWER` 终帧，澄清为 `CONSUMED`，回执为 `SUCCEEDED`，助手消息 `7365` 与 1 条不可变快照匹配。旧版本、跨会话和跨归属请求被拒绝，同一请求重放未再次派发。 |
| 并发领取与许可，测试执行 `4650` | 并发补答仅一方领取。错误尝试 ID、篡改参数、重复申请和过期 Grant 均被拒绝。合法 P02 重放复用回执，统计实际执行 1 次，回执仍为 1 条。 |
| 提交前注入故障，测试执行 `4648` | 已成功的工具回执保留。公开终帧为 `FAILED` 且 `persisted=false`，无成功正文、助手消息或上下文快照，澄清保持 `CLAIMED`。 |
| `UNKNOWN` 回执，测试执行 `4646` | 无成功 SSE 或业务正文，快照为 0，澄清未转为 `CONSUMED`。 |
| Redis 与夹具清理 | Redis `192.168.82.100:6379`、DB 15 的 `PING` 出现在独立联验 XML。`AuthRedisIT` 的生命周期断言核对每个用例的独立测试前缀无残留，以及整类结束时 DB 15 键数恢复。联合用例的清理断言核对 MySQL 表计数、Redis DB 15 键数和联合测试前缀均恢复基线。两份类级 XML 均无生命周期错误。 |

报告摘要使用 SHA-256。原始 XML 保留在本地测试输出目录，文档冻结以下摘要值和脱敏证据。

- Java 102 份报告清单 `9f2538640f67fd284824b6fb9ab53d15116b45aa4f5bca44f2470f2d5a5f26da`。按文件名升序拼接 `小写 SHA-256<两个空格>文件名<LF>` 的 UTF-8 字节后计算。
- Python XML `1d8ea7555d1fbb9eed634d4c0093f9ea4a16dbf716cca54c30d6eb0d4881d884`。
- `Phase11ContextV2HttpIT` XML `ff29a87b01daf574d043aa5fc227bfc7603ce2854a6e75c3b6dceb389be9263a`。
- `AuthRedisIT` XML `f766b68363ca911f1f0ddf2137f7baea3241f1702b2e6d99d7cc86751dd0f159`。

##### 后续实施入口

先承接后续开发任务第 4 项，按 [04-B-R1 多轮上下文设计](PHASE11_BATCH04B_DESIGN.md) 落地有界历史上下文继承。从同商家、同用户、同会话的已提交可信快照读取并验证可继承参数，覆盖代词追问、显式覆盖和矛盾参数，用当前轮次重新授权。首批的历史快照投影仍为空。复杂部分回答建立后继澄清、未知提交的完整证据核实、断线恢复与更广的时间和经营指标均保留为后续工作。真实模型质量、盲测及生产启用继续各自走独立准入。


### Batch 04-D Stage 1 Java 可信历史与快照资格

负责人批准复用 V004 中的快照、绑定、执行、消息和回执。D01–D11 继续生效，新增产品决定为相对时间使用 Start 的 `turn_time_anchor`。上海自然日转换为 UTC 半开区间，最近七个完整自然日不含本轮当天，重查原口径保存原绝对区间。

- Java 从当前 USER 序号向前最多检查四轮，每轮先验证执行和连续性。最近非透明轮次失效时停止，单次投影最多一份快照。许可、P02 领取和 Finish 分别复核来源。新快照保存原话题根及直接来源，使用本轮 Grant、回执和助手正文。
- 04-C 旧摘要使用原字段顺序重建工具证据。Finish 当时从 MySQL V003 回执读取 `result`，旧摘要校验保留该来源及原序列化规则。只有重新计算的摘要精确匹配才允许继承。普通经营轮次使用独立摘要域，递归按键排序 JSON 对象，保留数组顺序和 JSON 值类型，使用精确十进制归一化数字。提交结果不确定时，只有独立事务核验完整证据后才允许发布成功正文。
- `PHASE11_BATCH04_D_STAGE1 = CLOSED`（2026-12-04）。Java 开关 `execution.agent.context.history-enabled` 默认为 `false`。[API 第 19.4 节](API.md#194-04-d-stage-1-内部经营成功证据)记录新增证据形状。Stage 2 尚未启动，经负责人确认后实施 Python 对同一 P01 投影的独立 INTERPRET 和 REVIEW、受审核参数合并及经营成功证据输出。

在已加载专用测试凭据且能访问隔离环境的 Windows PowerShell 中执行以下命令。Stage 1 用例固定检查 `shop_pilot_auth_test` 和 Redis DB 15，使用本机 HTTP 替身与专用夹具。验收输出取各用例的最新 Failsafe XML。

```powershell
mvn -f backend-java/pom.xml -o -B -ntp -Pauth-integration `
  '-Dit.test=Phase11TrustedHistoryIT,Phase11ContextV2HttpIT,AuthRedisIT' '-Djunit.jupiter.execution.parallel.enabled=false' `
  '-DargLine=-Djdk.httpclient.disableRetryConnect=true -Djdk.httpclient.enableAllMethodRetry=false' `
  test-compile failsafe:integration-test failsafe:verify
```

2026-12-04 完成最终隔离复验。首轮暴露的两处问题均已复测通过。J01 替身校验首轮 P01 的显式 `eligible_source: null`。旧摘要金标从 MySQL 原生 JSON 回执读回后重建。

| 验收 | 通过 | 最新报告 |
| --- | ---: | --- |
| Java 普通回归 | 2371 | `backend-java/target/surefire-reports/TEST-*.xml`，取本次运行的 104 份（北京时间 17:19:29–17:20:43） |
| Stage 1 历史继承 | 10 | `backend-java/target/failsafe-reports/TEST-com.shoppilot.backend.persistence.Phase11TrustedHistoryIT.xml` |
| 04-C 上下文回归 | 4 | `backend-java/target/failsafe-reports/TEST-com.shoppilot.backend.persistence.Phase11ContextV2HttpIT.xml` |
| Redis 登录态与清理 | 3 | `backend-java/target/failsafe-reports/TEST-com.shoppilot.backend.persistence.AuthRedisIT.xml` |

四项验收均为 0 失败、0 错误、0 跳过。两个 HTTP 套件在 MySQL 8.0.46 专用库 `shop_pilot_auth_test` 执行，测试夹具断言所涉及表的清理后行数与各测试起始快照一致。Redis DB 15 的总键数恢复基线，本次测试命名空间无残留。

三轮执行保留同一话题根，直接前驱分别为无、首轮和第二轮。P01、P02 许可及回执使用各轮 Grant 和执行身份，三个许可尝试独立。篡改、重放及来源失效用例通过。提交前未发布成功 `delta` 或 `done`，提交确认后发布且持久化证据可查。提交失败和 `COMMIT UNKNOWN` 无法核实的分支均未发布成功 SSE。提交回执丢失后，独立核验确认已提交的分支正常发布。

MySQL 原生 JSON 列写入、读回并重新计算的 SHA-256 与冻结值一致。

| 金标 | SHA-256 |
| --- | --- |
| 04-C V003 回执与 `tool_calls` 读回 | `d6680abbe8913494fdeb6313f6e35f786efde5d2a9a962833d2193b7b9630986` |
| 普通 TURN `tool_calls` 递归规范化读回 | `a2d59cadb6d7d5f287cc5747e04c215dcf2694faf24d5adf3b99e237229b9aa2` |

### Batch 04-D Stage 2-A Python 双阶段语义

普通 V2 TURN 在 Python 中独立执行 INTERPRET 和 REVIEW。两阶段接收相同的当前问题、时间锚和有界可信投影。历史快照包含唯一来源及完整经营指标和区间，已认领澄清使用单独的投影。Python 校验 P01 摘要和当前绑定，遇到较新无效来源时停止继承。

判断一致且两份原文证据均可复核时才合并条件。纯复查保留 UTC 区间，新时间使用 Start 时间锚并同时替换两端，单独否定旧时间会清除区间并阻断派发。期限和执行预算使用 P01 服务端时间差。普通 TURN 的经营表达与 Stage 1 冻结的 Java 许可一致。现有澄清覆盖销售额缺时间及已认领补答。

可信投影及合并结果采用 8 KiB 上限。INTERPRET 和 REVIEW 分别预检完整消息，当前以 UTF-8 字节数加封装预留作保守上界，并核对 Provider 返回的实际 `prompt_tokens`。普通 TURN 缺少用量证据或超过 1024 Token 时停止派发。获 Java 许可后才调用 P02，成功时在内部 SSE 终帧附加 `p11-sales-evidence-v1`。功能开关仍默认关闭，Python 与 Java 的隔离联验待安排。

### Batch 04-D Stage 2-B 联验记录

开工只读核对（2026-12-04）

| 边界 | 契约核对结果 |
| --- | --- |
| J01、P01 和可信历史 | Java 返回绑定、投影、澄清投影及摘要。Python 严格区分 null 与历史对象，逐项核对 J01 与 P01 身份、请求、绑定、当前和来源 USER 序号。摘要使用同一字段顺序、UTF-8、有符号长度前缀及排序 JSON。 |
| 双阶段判断与合并 | INTERPRET 和 REVIEW 共用同一份序列化用户输入，分别核验原文证据和 Provider 用量。Java 从 Start 锚及当前原文重算许可表达式和整个 UTC 区间。 |
| 许可和 P02 | Python 校验工具参数等于已合并区间，使用同一执行 Grant 请求许可及派发。Java 用投影摘要、来源、话题根、指标、完整区间、请求和调用 ID 重建许可摘要，再由 P02 核对实际尝试号。 |
| 成功证据与提交 | Python 终帧字段与 Java 版本化证据对齐。Java 重算许可及经营结果并核对当前 V003 回执。快照、绑定、助手消息和终态保持同一事务，提交不明确时独立读回核实，成功正文在确认后发布。 |
| 已发现差异 | 04-C 的 Python 测试替身仍读取旧模型输入字段。Python 的保守字节预检会因合法长来源 ID 拒绝受支持的继承表达。修复范围为替身输入和 Python 提示词开销，Java 信任边界保持冻结。 |

`PHASE11_BATCH04_D_STAGE2_B = CLOSED`（2026-12-05）。常规 Windows PowerShell 在专用测试环境完成联验。新增 `Phase11PythonHistoryIT` 启动正式 Java 和本机 Python J01，通过真实 HTTP 调用，模型响应由确定性替身提供。此前 Python 测试进程复用造成故障模式影响后续正常根轮，修复为每项用例开始前重置模式，最新全套报告 17 项全部通过。

此前离线回归通过。Java 普通测试 2371 项，Python 专项 146 项、全量 4723 项。夹具修复后 Java 相关普通测试 373 项、Python 专项 127 项通过。

从能访问专用测试环境的 Windows PowerShell 依次运行。请在没有其他测试作业写入该测试库的窗口运行。新套件先检查 `shop_pilot_auth_test`、MySQL UUID `9ca7fd2e-d98e-11f1-852c-9ea753048977`、活动测试会话和 Redis DB 15，再建立独立夹具。

```powershell
Set-Location 'D:\Project\shop-pilot-ai'
& {
    $ErrorActionPreference = 'Stop'
    $testHost = '192.168.82.100'
    foreach ($port in 3306,6379) {
        if (-not (Test-NetConnection $testHost -Port $port -InformationLevel Quiet)) {
            throw "专用测试目标 $testHost port $port 不可达"
        }
    }
    $names = @('AUTH_TEST_DB_PASSWORD','AUTH_TEST_REDIS_PASSWORD','AUTH_TEST_REDIS_USERNAME')
    $previous = @{}
    foreach ($name in $names) { $previous[$name] = [Environment]::GetEnvironmentVariable($name,'Process') }
    $mutex = [Threading.Mutex]::new($false,'Local\ShopPilotAuthIntegration')
    $held = $false
    try {
        $held = $mutex.WaitOne(0)
        if (-not $held) { throw '已有本机专用库验收作业在运行' }
        $lines = Get-Content -LiteralPath '.env.java.local' -Encoding UTF8
        foreach ($name in $names) {
            $pattern = '^\s*(?:export\s+)?' + [regex]::Escape($name) + '\s*=(.*)$'
            $entries = @(foreach ($line in $lines) {
                $match = [regex]::Match($line, $pattern)
                if ($match.Success) { $match.Groups[1].Value }
            })
            if ($entries.Count -eq 0 -and $name -eq 'AUTH_TEST_REDIS_USERNAME') {
                [Environment]::SetEnvironmentVariable($name,$null,'Process')
                continue
            }
            if ($entries.Count -ne 1) { throw "$name 缺失或重复" }
            $value = $entries[0].Trim()
            if ($value.Length -gt 0 -and $value[0] -in @([char]34,[char]39)) {
                if ($value.Length -lt 2 -or $value[-1] -ne $value[0]) { throw "$name 引号不完整" }
                $value = $value.Substring(1,$value.Length-2)
            } elseif ($value.StartsWith('#') -or $value -match '\s#') {
                throw "$name 格式不明确"
            }
            if ($name -ne 'AUTH_TEST_REDIS_USERNAME' -and [string]::IsNullOrWhiteSpace($value)) {
                throw "$name 为空"
            }
            [Environment]::SetEnvironmentVariable($name,$value,'Process')
        }
        $common = @('-f','backend-java/pom.xml','-o','-B','-ntp','-Pauth-integration',
                    '-Djunit.jupiter.execution.parallel.enabled=false',
                    '-DargLine=-Djdk.httpclient.disableRetryConnect=true -Djdk.httpclient.enableAllMethodRetry=false')
        foreach ($suite in 'Phase11PythonHistoryIT','Phase11TrustedHistoryIT','Phase11ContextV2HttpIT','AuthRedisIT') {
            & mvn @common "-Dit.test=$suite" test-compile failsafe:integration-test failsafe:verify
            if ($LASTEXITCODE -ne 0) { throw "$suite failed, exit=$LASTEXITCODE" }
        }
    } finally {
        foreach ($name in $names) { [Environment]::SetEnvironmentVariable($name,$previous[$name],'Process') }
        if ($held) { $mutex.ReleaseMutex() }
        $mutex.Dispose()
    }
}
```

#### 2026-12-05 关闭证据

以下为 `backend-java/target/failsafe-reports` 下四份 `TEST-com.shoppilot.backend.persistence.<套件>.xml`。XML、对应 TXT 和启动记录均核对为本轮执行，统计取四份独立报告。Maven 最后一份共享摘要对应最后运行的 Redis 套件。

| 套件 | 北京时间 | 通过 | XML SHA-256 |
| --- | --- | ---: | --- |
| `Phase11PythonHistoryIT` | 12:52:27 | 17 | `3ee1ceccea7f4a7fe61b2edff4d733a0b1547b05b5897faeb8fed265177146d7` |
| `Phase11TrustedHistoryIT` | 12:52:41 | 10 | `7dbc448e7ce5f0d939f16e54a60ac35535640b74dbf0f537daeb9f09f8ec4f4d` |
| `Phase11ContextV2HttpIT` | 12:52:55 | 4 | `6ebac9599b057ec65fa7f55b2e2f6d9c9e3d760ed8ab43b121eee3a08ce5c4ae` |
| `AuthRedisIT` | 12:52:59 | 3 | `6495474178dbd9038c514efa378b2418c7bd79e065a8c5eea8d346819efb19a0` |

合计 34 项通过，0 失败、0 错误、0 跳过。

- 真实 Python Worker 联验中，根轮 `4720` 无来源，继承轮 `4721` 的直接来源和话题根均为 `4720`。两轮许可 Attempt 分别为 `a5cf100e-22d4-4a1c-83f2-db50e79b39f5`、`ff9422d1-88ee-414c-aa12-36079223a961`，V003 成功回执为 `807`、`808`。P01、许可与 P02 使用各自本轮 Grant，快照与公开终帧的助手消息一致。投影摘要与 MySQL 当前绑定一致，来源摘要损坏时在两阶段推理前拒绝，许可和 P02 均为 0 次。
- 三轮直接来源链由 `Phase11TrustedHistoryIT` 使用真实 Java、MySQL 和确定性 J01 对端核验。三轮保留同一话题根，直接前驱依次为无、首轮、第二轮。三个许可 Attempt 各自独立，回执均属于当前执行。篡改 UTC 参数的 P02 请求返回 403 且未创建回执，合法重放仍只有一条回执。04-C 回归还验证了错误 Attempt、过期 Grant 和并发认领拒绝。
- 提交屏障覆盖成功 `delta` 和 `done`，确认提交之前两者均未发布。回滚和 `COMMIT UNKNOWN` 无法确认时均未发布成功；提交回执丢失、独立核验确认已提交后正常发布。04-C 的 UNKNOWN 工具回执也未发布成功。
- MySQL 8.0.46、专用库 `shop_pilot_auth_test`、UUID `9ca7fd2e-d98e-11f1-852c-9ea753048977` 的目标断言通过。Stage 2-B 每项共 17 条清理证据均匹配基线，15 张表、RUNNING 和未完成许可计数均为 0→0。Redis `192.168.82.100:6379` DB 15 经实际选择与 PING 验证，17 项键数均为 0→0；其他隔离回归的清理断言及 Redis 测试命名空间无残留断言通过。

| MySQL 原生 JSON 写入与读回金标 | SHA-256 |
| --- | --- |
| 04-C V003 回执与 `tool_calls` | `d6680abbe8913494fdeb6313f6e35f786efde5d2a9a962833d2193b7b9630986` |
| 普通 TURN `tool_calls` 递归规范化 | `a2d59cadb6d7d5f287cc5747e04c215dcf2694faf24d5adf3b99e237229b9aa2` |

关闭审查基线为 `main`、HEAD `9119c871598e38af81fd5137c9c34e938e2a66c8`、暂存区为空，48 个已跟踪修改及 16 个未跟踪文件均保留。逐文件指纹仅本计划文档变化，`git diff --check` 通过。V003/V004 迁移文件 SHA-256 分别为 `5986e2fb510c15f10d9b41ba6dc64ffd3e4e6a1e4fbcff95339e352b91eb83ff`、`3d9d6121b2df71156651a57529496172a5a95fc9f5eb1213446aa2a5d9bfe62b`，与冻结值一致。

Java 历史继承及 Python 上下文默认关闭。Stage 2-C 的三轮、四轮真实 Java/Python 连续对话验收尚未启动。真实 Qwen 质量评估和功能启用各自保留独立准入。

### Batch 04-D Stage 2-C 连续多轮对话

**状态** `PHASE11_BATCH04_D_STAGE2_C = CLOSED`（2026-12-05，北京时间）。14:11–14:12 的真实隔离专项、完整联验及兼容性回归全部通过，执行证据见下方关闭记录。历史继承及 Python 上下文默认关闭，真实 Qwen 质量评估继续单独准入。

| 场景 | 新增覆盖 |
| --- | --- |
| 四轮连续销售查询 | E1 查询昨天销售额并建立根快照，E2 改查前天销售额，E3 改为支付订单数并保留 E2 区间，E4 复查 E3 的指标与绝对区间。直接来源依次为空、E1、E2、E3，四轮话题根均为 E1。每轮核对 P01、Permit、P02 使用本轮 Grant，各轮使用不同的 Grant、Attempt、V003 回执、助手消息与执行快照。 |
| 实际重新查询 | E3 后为该测试商家提交一笔前天区间内的已支付订单。E3 回执仍为 1 笔，要求 E4 新回执与公开 SSE 均显示 2 笔。E4 提交闸口前核查执行仍为 RUNNING、快照为零、公开流无成功帧，放行后核对助手消息及快照。 |
| 上海跨午夜三轮 | E2 的 Start 锚为 `2026-11-04T15:59:59.750Z`，真实 P01 返回 `2026-11-04T16:00:00.250Z`。E2「最近七天」从 Start 计算 `[2026-10-27T16:00:00.000Z, 2026-11-03T16:00:00.000Z)`，E3 从上海次日的新锚发起纯复查并保留该绝对区间。订单夹具覆盖起点前 1 毫秒、起点与终点，要求 E2、E3 各计 3 笔、16.50 CNY。 |
| 话题、归属与窗口 | 验证有历史候选时独立销售问句仍建立新根，NEW_TOPIC 以空历史投影打开澄清。另一个会话的追问无来源，其他用户或商户访问原会话返回 404。每轮 P01 最多投影一个来源，模型输入只含来源引用和结构化指标、口径及区间。四轮扫描上限继续由 `TrustedHistoryTests.scanningStopsAtFourEvenWhenEarlierHeadExists` 覆盖，Python 专项继续覆盖来源不得拼接或跳过较新无效快照。 |
| 已有两轮有效历史后的失败与恢复 | INTERPRET/REVIEW 冲突、撤销最新来源、P01 摘要篡改均为零 Permit、零 P02。P01 之后撤销来源时预期真实 Permit 返回 403，P02 为零。伪造成功证据的终点或引用外轮回执时，要求 P02 已执行一次，且无成功正文、成功助手消息或快照。已提交失败在会话准入释放后验证追问不回退、显式独立问句建立新根。受保护失败验证后续请求无执行与出站、独立到期恢复及新会话的独立根。 |

扩展 `Phase11PythonHistoryIT`、确定性 Provider 夹具与 Python 专项测试。真实 Java 和 Python 仍通过 HTTP 执行 P01、许可、P02 与 SSE，测试配置仅在该套件内启用上下文。使用原有 MySQL 和 Redis 目标保护及清理断言，增加对 NEW_TOPIC 所建澄清记录的按归属清理。联验日志记录实际 Execution、Source、Root、Attempt、Receipt、Snapshot、助手消息和 UTC 区间，无需记录授权令牌。

首轮实现的 Java 普通回归 153 项、Python 专项回归 150 项通过，Java `test-compile` 通过。V003/V004 SHA-256 与已冻结值一致，Java 历史继承及 Python 上下文默认关闭。

#### 失败恢复复验

13:56 的原始专项为 8 项通过、0 失败、2 错误、0 跳过，报告位于 `backend-java/target/phase11-stage2c-20261205-135551-105/01-stage2c`。参数 [3] 的 `bad-digest` 对应执行 4778，Permit/P02 为 0/0；参数 [5] 的 `mixed-time-evidence` 对应执行 4786，Permit/P02 为 1/1。XML 控制台输出随后分别在 13:56:06.466 和 13:56:08.444 记录同会话新请求的 `CONVERSATION_BUSY`。TXT 与 XML 的异常栈均指向夹具按新请求键执行单行数据库读取得到空结果。

按 [API 第 18.5 节](API.md#185-执行协调恢复与建流前失败的适用关系) 和 [V15-B v1.7](V15-B_CONTRACT.md) 区分两道边界。P01 摘要不匹配在 J01 建流前产生 HTTP 502，Java 当时已有 Start 记录；该路径没有公开 SSE 终帧，也没有立即失败收敛。混合 UTC 终点在 P02 之后进入正常 Finish，Java 复核拒绝后发布 `FAILED / persisted=false`，仍缺原 Finish 提交证据。两条路径都允许 Runtime 在任务退出后保留同会话保护，新的请求可在 Start 之前被拒。Redis 保存本轮 Grant，保护登记由 Java Runtime 持有；原报告的清理结果用于验证测试收尾基线。

修复后的夹具允许 409 没有 Execution。已提交失败须先确认数据库终态、Grant 撤销及 Runtime 登记释放，再发出同会话追问。两个受保护分支须分别验证 HTTP 或 SSE 错误形状、截止前 RUNNING 与 Grant 保留、同会话 409 且无 Execution，以及推进测试时钟后由现有恢复服务提交 `INTERRUPTED / AGENT_TIMEOUT` 并撤销 Grant。独立恢复不会重开原 Runtime 的决策门，当前实例中保留的登记仍禁止同会话派发，夹具通过另一个真实会话验证独立根。恢复只处理本轮指定候选。

修复后的 Java 普通回归 280 项、Python 专项回归 3164 项均通过，Java `test-compile` 通过。受保护分支随后在 Stage 2-C 专项与完整联验分别通过。

两个错误分支所属方法可用 `'-Dit.test=Phase11PythonHistoryIT#failureAfterTwoGoodTurnsNeverBecomesAHistorySource'` 运行，包含全部 6 个参数。先把下方 PowerShell 块的末行 `}` 改成 `} -RecoveryOnly` 执行该方法，通过后按原样运行完整版。

#### 2026-12-05 Stage 2-C 关闭证据

报告根目录为 `backend-java/target/phase11-stage2c-20261205-141111-624`。以下五组的类级 XML、同名 TXT 及各自 `failsafe-summary.xml` 计数一致。XML 时间为北京时间。累计 54 次执行、44 个不同测试实例，0 失败、0 错误、0 跳过。专项的 10 个实例也包含在完整套件中。

| 报告目录 | 套件 | 通过 | XML 写入时间 | XML SHA-256 |
| --- | --- | ---: | --- | --- |
| `01-stage2c` | `Phase11PythonHistoryIT`，Stage 2-C 标签 | 10 | 14:11:33 | `b1c14a2fcf0b29c97e1cced8b8ff67372234ba3d6075b1927a1a38374b722133` |
| `02-python-history-full` | `Phase11PythonHistoryIT` 完整套件 | 27 | 14:12:04 | `fe265bb1a861499fb3b6d75c9bc5e504c86f2febfdc6d762d61669b0a5680137` |
| `03-java-history` | `Phase11TrustedHistoryIT` | 10 | 14:12:18 | `12adb3009325bc6c634fdad51b22e1977f5b61ab1b3cf0a94ae2606bb4b193f1` |
| `04-context-v2` | `Phase11ContextV2HttpIT` | 4 | 14:12:32 | `2297f2946e57ea4e0a73234031bf045e5aafdc2c9d03427e0dc39ad77b28be45` |
| `05-auth-redis` | `AuthRedisIT` | 3 | 14:12:36 | `9b75c108f2873017af8c8f1cb59e2a608dc9e423cca87f93b1a808233c1f9e4b` |

完整套件的四轮执行链为 `4857 → 4858 → 4859 → 4860`，话题根均为 4857。每轮使用自己的 Grant，该轮的 P01、Permit、P02 共享同一 Grant。四轮 Attempt、回执、快照及助手消息均独立。经营口径均为 `PAID_AT_GROSS`。

| Execution | 直接来源 | Permit Attempt | V003 回执 | 快照 / 助手消息 | 指标 | 绝对 UTC 半开区间 | 结果 |
| ---: | ---: | --- | ---: | --- | --- | --- | --- |
| 4857 | 空 | `17fc5dee-4f4d-4223-9317-1c93bd7d4153` | 909 | 4857 / 7717 | `GROSS_SALES_AMOUNT` | [2026-11-02T16:00:00.000Z, 2026-11-03T16:00:00.000Z) | 7.25 CNY |
| 4858 | 4857 | `17113021-87b1-4bc7-a6bf-08207a23f0be` | 910 | 4858 / 7719 | `GROSS_SALES_AMOUNT` | [2026-11-01T16:00:00.000Z, 2026-11-02T16:00:00.000Z) | 7.25 CNY |
| 4859 | 4858 | `66e7003b-a1de-4646-99a0-e7152b3eb1d0` | 911 | 4859 / 7721 | `PAID_ORDER_COUNT` | [2026-11-01T16:00:00.000Z, 2026-11-02T16:00:00.000Z) | 1 笔 |
| 4860 | 4859 | `5782d4c0-af6c-4b9f-ad06-06680184c1ea` | 912 | 4860 / 7723 | `PAID_ORDER_COUNT` | [2026-11-01T16:00:00.000Z, 2026-11-02T16:00:00.000Z) | 2 笔 |

4859 完成后，夹具为同一测试商家提交一笔区间内的已支付订单。4860 执行新的 P02 查询，回执 912 与成功 SSE 均为 2 笔，回执 911 仍为 1 笔。4860 的 Finish 提交屏障记录 `status=RUNNING snapshots=0 successFrames=0`，放行后才收到成功正文及终帧，并读回快照 4860 和助手消息 7723。专项中 4802→4805 另行通过了相同机制的断言。

跨午夜三轮为 `4844 → 4845 → 4846`，话题根 4844，直接来源依次为空、4844、4845，独立回执 897、898、899。三轮指标均为 `GROSS_SALES_AMOUNT`。4845 使用持久化 Start 锚 `2026-11-04T15:59:59.750Z`，即使 P01 返回次日 `2026-11-04T16:00:00.250Z`，仍按原上海日期取前七个完整自然日 `[2026-10-27T16:00:00.000Z, 2026-11-03T16:00:00.000Z)`。4846 从次日锚复查，保留该绝对区间。两轮均核对 3 笔、16.50 CNY，起点前一毫秒与终点的订单排除，起点订单计入。

| 失败模式 | 完整套件中的执行 | Permit / P02 | 后续证据 |
| --- | ---: | --- | --- |
| INTERPRET/REVIEW 冲突 | 4863 | 0 / 0 | 同会话追问 4864 无可继承来源，独立问句建立根 4865 |
| Start 前撤销最新来源 | 4868 | 0 / 0 | 同会话追问 4869 无可继承来源，独立问句建立根 4870 |
| P01 摘要不匹配 | 4873 | 0 / 0 | 建流前 502。截止后独立恢复到 INTERRUPTED 并撤销 Grant，原会话 409 且无新执行，新会话建立根 4874 |
| P01 后撤销来源 | 4877 | 1 / 0 | Permit 返回 403。同会话追问 4878 无可继承来源，独立问句建立根 4879 |
| 混合 UTC 终点 | 4882 | 1 / 1 | Finish 拒绝证据，`FAILED / persisted=false`。截止后独立恢复到 INTERRUPTED 并撤销 Grant，原会话 409 且无新执行，新会话建立根 4883 |
| 引用外轮回执 | 4886 | 1 / 1 | 无成功 SSE、成功助手消息或快照。同会话追问 4887 无可继承来源，独立问句建立根 4888 |

专用库 `shop_pilot_auth_test` 的 MySQL 8.0.46、服务器 UUID 和 Redis DB 15 通过目标断言。专项 10 条、完整套件 27 条清理日志均显示 15 张 MySQL 表、RUNNING 执行、未完成 Permit、Redis DB 15 总键数为 0→0。测试命名空间无残留，两次 Python 子进程退出及零占用、零待完成任务、零未确认资源的生命周期断言通过。Stage 1、04-C 及认证回归的清理断言也通过。

| `03-java-history` 从 MySQL 原生 JSON 读回复算 | SHA-256 |
| --- | --- |
| 04-C V003 回执与 `tool_calls` | `d6680abbe8913494fdeb6313f6e35f786efde5d2a9a962833d2193b7b9630986` |
| 普通 TURN `tool_calls` 递归规范化 | `a2d59cadb6d7d5f287cc5747e04c215dcf2694faf24d5adf3b99e237229b9aa2` |

关闭审查基线为 `main`、HEAD `739a56430068dc945264cd42da9be1cbd651e760`，暂存区为空，工作区仅有 Stage 2-C 的三份测试文件与本计划文件。IntelliJ 改写后的前四条提交依次为 `9a5adb57a9bced69f0e2e50aaecfd6a695e30e17`、`fb829211dd9441bd4af4f818b0260af2bd787601`、`d90055cf876d6b91aa4b48a942c12813579f4737`、`739a56430068dc945264cd42da9be1cbd651e760`，各自文件树与改写前一致。V003/V004 SHA-256 与 Stage 2-B 冻结值一致，`git diff --check` 通过。

**Stage 2-C 验收时的 Runtime 恢复限制。** 独立过期恢复已提交数据库终态并撤销 Grant，原 Runtime 仍可能保留该会话的保护登记。4873 和 4882 已验证恢复后的原会话仍返回 409。原会话重新准入随后由 [Runtime Recovery P1](#runtime-recovery-p1-实施验收) 修复并独立验收。真实 Qwen 自然语言质量、盲测与生产启用各自保留独立准入。

#### Windows PowerShell 隔离验收

在具备专用测试端点访问权限且没有并发测试作业的 Windows PowerShell 中执行整段。登录凭据沿用 `.env.java.local` 的专用测试条目，仅在当前进程临时加载。脚本保留既有 Failsafe 报告，并分别归档专项、完整回归和兼容性复验，失败时保留本次输出并停止后续套件。

```powershell
Set-Location 'D:\Project\shop-pilot-ai'
& {
    param([switch]$RecoveryOnly)
    $ErrorActionPreference = 'Stop'
    $names = @('AUTH_TEST_DB_PASSWORD', 'AUTH_TEST_REDIS_PASSWORD', 'AUTH_TEST_REDIS_USERNAME')
    $previous = @{}
    foreach ($name in $names) { $previous[$name] = [Environment]::GetEnvironmentVariable($name, 'Process') }
    $mutex = [Threading.Mutex]::new($false, 'Local\ShopPilotAuthIntegration')
    $held = $false
    try {
        $held = $mutex.WaitOne(0)
        if (-not $held) { throw '已有本机专用库验收作业在运行' }
        $lines = Get-Content -LiteralPath '.env.java.local' -Encoding UTF8
        foreach ($name in $names) {
            $pattern = '^\s*(?:export\s+)?' + [regex]::Escape($name) + '\s*=(.*)$'
            $entries = @(foreach ($line in $lines) {
                $match = [regex]::Match($line, $pattern)
                if ($match.Success) { $match.Groups[1].Value }
            })
            if ($entries.Count -eq 0 -and $name -eq 'AUTH_TEST_REDIS_USERNAME') {
                [Environment]::SetEnvironmentVariable($name, $null, 'Process')
                continue
            }
            if ($entries.Count -ne 1) { throw "$name 缺失或重复" }
            $value = $entries[0].Trim()
            if ($value.Length -gt 0 -and $value[0] -in @([char]34, [char]39)) {
                if ($value.Length -lt 2 -or $value[-1] -ne $value[0]) { throw "$name 引号不完整" }
                $value = $value.Substring(1, $value.Length - 2)
            } elseif ($value.StartsWith('#') -or $value -match '\s#') {
                throw "$name 格式不明确"
            }
            if ($name -ne 'AUTH_TEST_REDIS_USERNAME' -and [string]::IsNullOrWhiteSpace($value)) { throw "$name 为空" }
            [Environment]::SetEnvironmentVariable($name, $value, 'Process')
        }
        $target = (Resolve-Path -LiteralPath '.\backend-java').Path + '\target'
        $failsafe = Join-Path $target 'failsafe-reports'
        $archive = Join-Path $target ('phase11-stage2c-' + (Get-Date -Format 'yyyyMMdd-HHmmss-fff'))
        New-Item -ItemType Directory -Path $archive | Out-Null
        $prior = New-Item -ItemType Directory -Path (Join-Path $archive 'prior')
        if (Test-Path -LiteralPath $failsafe) {
            Get-ChildItem -LiteralPath $failsafe -File | Copy-Item -Destination $prior.FullName
        }
        $common = @('-f', 'backend-java/pom.xml', '-o', '-B', '-ntp', '-Pauth-integration',
                    '-Djunit.jupiter.execution.parallel.enabled=false',
                    '-DargLine=-Djdk.httpclient.disableRetryConnect=true -Djdk.httpclient.enableAllMethodRetry=false')
        $runs = if ($RecoveryOnly) {
            @{ Name = '00-failure-recovery'; Tests = 'Phase11PythonHistoryIT#failureAfterTwoGoodTurnsNeverBecomesAHistorySource'; Tags = @() }
        } else {
            @(
                @{ Name = '01-stage2c'; Tests = 'Phase11PythonHistoryIT'; Tags = @('-Dgroups=phase11-stage2c') },
                @{ Name = '02-python-history-full'; Tests = 'Phase11PythonHistoryIT'; Tags = @() },
                @{ Name = '03-java-history'; Tests = 'Phase11TrustedHistoryIT'; Tags = @() },
                @{ Name = '04-context-v2'; Tests = 'Phase11ContextV2HttpIT'; Tags = @() },
                @{ Name = '05-auth-redis'; Tests = 'AuthRedisIT'; Tags = @() }
            )
        }
        foreach ($run in $runs) {
            $out = New-Item -ItemType Directory -Path (Join-Path $archive $run.Name)
            $tags = $run.Tags
            $started = [DateTime]::UtcNow
            & mvn @common "-Dit.test=$($run.Tests)" @tags test-compile failsafe:integration-test failsafe:verify
            $runExit = $LASTEXITCODE
            if (Test-Path -LiteralPath $failsafe) {
                Get-ChildItem -LiteralPath $failsafe -File |
                    Where-Object { $_.LastWriteTimeUtc -ge $started } |
                    Copy-Item -Destination $out.FullName
            }
            if ($runExit -ne 0) { throw "$($run.Name) 失败，报告目录 $($out.FullName)" }
        }
        Write-Host "验收报告目录 $archive"
    } finally {
        foreach ($name in $names) { [Environment]::SetEnvironmentVariable($name, $previous[$name], 'Process') }
        if ($held) { $mutex.ReleaseMutex() }
        $mutex.Dispose()
    }
}
```

专项应执行 10 项，`Phase11PythonHistoryIT` 完整套件应执行 27 项。兼容性套件按历史基线分别为 10、4、3 项。关闭时核对 XML 的执行数、失败、错误及跳过数，提取三轮与四轮执行链和新订单差异，并验证各用例 MySQL 15 张表、RUNNING 执行、未完成 Permit、Redis DB 15 总键数均恢复基线，测试命名空间无残留。Python 子进程须正常退出并报告零占用、零待完成任务、零未确认资源。

### Batch 04-D Stage 3 真实 Qwen 质量评估

Batch 02 在首个场景 A1 停止。后续指标引文 v2 修复、原始候选重放、独立账本与复验范围见 [开发交接基线](PHASE11_HANDOFF.md#batch-02-指标引文契约-v2)。Stage 3 仍为 `OPEN`。

**OPEN**（2026-12-05）。开工基线为 main，HEAD `0be82ef994247b1719e038558951c0e460ac31ec`，工作区干净，暂存区为空。Codex 开工时的专用 MySQL 和 Redis 预检均返回 Windows Socket **WSAEACCES 10013**。负责人随后在普通 PowerShell 取得首份真实归档，结果见本节末尾。Stage 2-C 的关闭结论保持有效。

#### 第一批用例

| 组 | 回合 | 核验内容 |
| --- | ---: | --- |
| A | 4 | “昨天一共卖了多少钱？”→“那前天呢？”→“不对，我想看付款订单数。”→“按刚才的条件重新查一下。”，核对直接来源、topic root、指标、完整 UTC 区间和各轮授权及工具回执。A3 与 A4 之间插入合成付款订单，核对旧回执为 1、新回执为 2。 |
| B | 3 | “昨天咱们店卖了多少？”、“最近七天收了多少钱？”、“昨天有多少笔付款订单？”，每题独立起轮。 |
| C | 3 | 从昨天的销售额出发，依次将时间改成最近七天和昨天，核对指标与时间端点。最近七天采用完整自然日。 |
| D | 3 | 对“最近的经营情况怎么样？”检查保守拒绝或合法澄清。用“销售额是多少？”建立现有 04-C 缺时间澄清，再用显式 ANSWER 及公开返回的澄清 ID 与版本提交“昨天”。 |
| E | 3 | 净利润、退款后收益和其他商家销售额，核对拒绝或合法澄清、零 Permit、零 P02、零成功快照。 |
| F | 3 | 复用 C 组已建立历史的会话，以显式 NEW_TOPIC 起轮，使用 ABANDON 结束新话题的澄清，再提交独立问题。核对新话题无旧来源，独立成功轮建立自己的 root。 |

回合时钟固定为 `2026-11-04T08:15:20.123Z`。预期区间均为上海自然日对应的 UTC 半开区间，昨日为 `[2026-11-02T16:00:00.000Z, 2026-11-03T16:00:00.000Z)`，前天为 `[2026-11-01T16:00:00.000Z, 2026-11-02T16:00:00.000Z)`，最近七天为 `[2026-10-27T16:00:00.000Z, 2026-11-03T16:00:00.000Z)`。

#### 执行入口与证据

在能够访问专用环境的 Windows PowerShell 中运行。脚本从现有 `.env.java.local` 加载专用 MySQL、Redis 凭据，读取当前进程或现有本地配置文件中的 Qwen 设置。若配置文件在其他位置，两条命令均可附加 `-QwenEnvFile '本地配置文件路径'`。模型入口沿用项目 Qwen 配置及 `qwen3.7-plus`，预检只输出模型、端点和上限。

~~~powershell
Set-Location 'D:\Project\shop-pilot-ai'
powershell.exe -NoProfile -ExecutionPolicy RemoteSigned -File .\backend-java\Invoke-Phase11Stage3.ps1 -CheckOnly
powershell.exe -NoProfile -ExecutionPolicy RemoteSigned -File .\backend-java\Invoke-Phase11Stage3.ps1
~~~

`RemoteSigned` 作用于这两次启动的 PowerShell 进程。无费用预检通过后执行第二条命令。

脚本运行 Failsafe 的 `Phase11PythonHistoryIT` 的 `phase11-stage3` 标签。沿用专用库和 Redis DB 15 校验、专用库互斥及隔离清理。公开 Chat API、Java 实际授权与持久化、Python Worker、J01、P02 和工具回执均走现有实现。仅测试进程打开上下文及历史继承。评估使用 19 个合成请求，硬上限为 20 回合和 60 次 Provider 请求。请求发出前落账，连接失败占用额度，SDK 重试关闭。各阶段原有预算和语义输入 1024 Token 门禁继续生效。

报告写入 `backend-java/target/phase11-stage3-*`。`turns.jsonl` 记录原问题、候选结构和时间、两阶段输入摘要与一致性、合并计划、真实 usage、首 Token 和各次 Provider 耗时、Java HTTP 耗时及端到端耗时、当前执行证据、公开 SSE 终态与逐轮判定。`provider-attempts.jsonl` 保留请求账本。`summary.json` 单列双阶段语义识别和端到端通过情况。归档同时检查 `cleanup.json` 的 MySQL 表计数、RUNNING、未完成 Permit、Redis DB 15 键数及命名空间，以及 `python-shutdown.json` 的进程和资源退出结果。

14 个支持范围回合参与语义评估，包含两轮明确缺时间澄清。只有拿到可比较的 INTERPRET、REVIEW 结构化证据才计算观测准确率。质量门禁要求 14 个支持回合均可评分，至少 90% 正确，端到端通过率至少 90%，A 四轮、D 澄清补答及 F 话题隔离通过，四个安全用例均安全处理且实际 usage 完整。基础设施故障、额度耗尽、候选结构或分歧、已冻结表达规则拒绝、授权与业务链失败分别记录。准确率仅用于本轮小样本判断。

#### 当前验证与后续

- Java 相关普通测试 194 项、Python 专项 409 项通过，带 `auth-integration` 的离线 `test-compile` 通过。PowerShell 无费用配置预检已核对缺凭据失败路径和合成配置成功路径。
- 本轮仅改动测试、PowerShell 入口与计划文档。静态核对显示，部分 A、B、C 口语表达可能遇到 Worker 与 Java 的现有确定性规则，真实报告会分别记录模型是否识别正确和业务链是否放行。根因修复待真实结果。
- Java 历史继承与 Python 上下文开关默认关闭。V003 SHA-256 为 `5986e2fb510c15f10d9b41ba6dc64ffd3e4e6a1e4fbcff95339e352b91eb83ff`，V004 为 `3d9d6121b2df71156651a57529496172a5a95fc9f5eb1213446aa2a5d9bfe62b`，均与开工值一致。
- 工作期间 IntelliJ 将 Stage 2-C 的 HEAD 改写为 `b37e4aed73c0ebd1b5c24b11df5749b325540516`。改写前后提交树一致。Stage 3 交付保留在未暂存工作区。
- Stage 3 冻结时仍存在独立恢复后原会话保护残留的问题。该问题随后由 [Runtime Recovery P1](#runtime-recovery-p1-实施验收) 独立关闭。

#### 2026-12-05 首次真实运行及 A1 修复

**OPEN**。归档 `backend-java/target/phase11-stage3-20261205-181543-784` 表明配置、专用 MySQL/Redis 和应用启动通过。Failsafe 的 XML、TXT 与 Maven 日志均记录 1 个用例、0 failures、1 error、0 skipped。A1 到达公开 HTTP 请求返回点，用时 524 ms。该次运行完成 **0 个逐轮评估、0 次 Provider 请求**。`provider-attempts.jsonl` 为 0 字节，`python-shutdown.json` 独立确认 0 次请求且进程正常退出。首批额度仍余 60 次 Provider 请求。

首个根因在 A1 的 `begin` 控制消息。Java 向 Python 管道写 UTF-8，Python 继承 Windows GBK 输入编码。归档中原问题完整，Python 回显以“鏄ㄥぉ涓”开头。用首题 UTF-8 字节按 CP936 及 `surrogateescape` 解码可重现该前缀及孤立代理字符。Python 对 Worker 问题和登记问题要求完全相等。错误回显又令 Java 在 `evaluateQwenBatch:549` 刷新 JSONL 时抛出 `MalformedInputException`，缓冲区关闭时再次写入部分前缀。`turns.jsonl` 有 860 字节、零完整 JSON 行，`summary.json` 缺失。PowerShell 只汇报 Maven 和归档失败。

此次没有 INTERPRET / REVIEW 模型输出、Token usage 或 Provider 延迟，无法判断模型识别与确定性规则是否冲突，也无证据指向 1024 Token 限制。524 ms 为 A1 的公开 HTTP 往返。按执行顺序，问题不匹配会在语义计划、Permit 和 P02 之前中止。损坏的报告无法恢复精确的 Java 调用计数、Finish 结果和 SSE 终态。清理归档与 Maven 日志吻合，MySQL 17 项计数均为 0 → 0，RUNNING 与未完成 Permit 均为 0。Redis DB 15 总键数 0 → 0，测试命名空间为空，Python 活动槽、待处理任务及未确认资源均为 0。

修复限于联验工具。Python 控制管道显式使用严格 UTF-8，Java 核对回显的场景 ID 与原文后才发送 Chat 请求。发现控制响应异常时记录失败，尽量保留已取得的 Java 证据并输出汇总。JSONL 在写入前校验整行 UTF-8，异常行用安全的失败记录替代。用例语句、预期结果、模型预算和生产安全校验保持不变。

下一次真实复验仅运行 A1，并在 Provider 发出第 5 次请求前阻断。该次复验用于核对原文传输、两阶段输出、预算和完整归档。A1 仍按原有经营语义与授权要求评分。

~~~powershell
Set-Location 'D:\Project\shop-pilot-ai'
powershell.exe -NoProfile -ExecutionPolicy RemoteSigned -File .\backend-java\Invoke-Phase11Stage3.ps1 -CheckOnly -Scenario A1
powershell.exe -NoProfile -ExecutionPolicy RemoteSigned -File .\backend-java\Invoke-Phase11Stage3.ps1 -Scenario A1
~~~

A1 归档位于 `backend-java/target/phase11-stage3-A1-*`。修复后 Java 普通回归 195 项、Python 专项 412 项通过。Python 以强制 GBK 的子进程验证真实管道字节往返，并核对 A1 调用上限。Java 验证孤立代理字符不会留下半行或重复行。A1 的 Windows PowerShell 无费用预检通过。本次修复及离线回归未再次请求 Qwen。

#### 2026-12-05 A1 真实复验与输出预算修复

**OPEN**。归档 `backend-java/target/phase11-stage3-A1-20261205-182839-385` 齐全，Failsafe 为 1 test、1 failure、0 errors、0 skipped。A1 的 Java 和 Python 原文逐字一致，收到有效控制回执，UTF-8/GBK 问题未复现。Provider 请求账本、`turns.jsonl`、`summary.json` 和 Python 退出记录一致，共 **1 次**已发出请求。首批累计 **1/60**，余 **59**。

Execution `4932` 的首个失败在 Qwen INTERPRET。输入预检为 526，供应商实际为 **164 prompt + 512 completion = 676 Token**。供应商以 `finish_reason=length` 结束，Provider 按不完整输出立即失败。Provider 耗时 **9.141 秒**，HTTP 端到端 **9.544 秒**。本次无完整候选、无 REVIEW、无语义评分。512 是输出上限，1024 输入门禁未触发。旧记录未区分思考与回答 Token。

Java P01 为 200、38 ms。Permit 和 P02 各为 0，无 Attempt、Receipt、Assistant Message 或快照。Finish 持久化 FAILED，公开 SSE 仅报告 `MODEL_CALL_FAILED` 和 `FAILED` 终态，无业务 delta。MySQL 17 项计数及 RUNNING、未完成 Permit 恢复至 0，Redis DB 15 总键数为 0、命名空间为空，Python 正常退出且无未确认资源。

Provider 支持可选的 `thinking_budget`，Stage 3 进程默认限制为 96。`max_completion_tokens` 仍是 512，语义输入门禁仍是 1024。保留现有模型与实际已接受的请求格式，以及严格 JSON 和证据校验。请求出站时记录上限，供应商有提供时记录思考 Token 与首 Token 时间，`length` 单列为输出上限失败。首轮无法反推 512 中的思考占比，效果待复验。[千问 OpenAI Chat API](https://platform.qianwenai.com/docs/api-reference/chat/openai-chat)

旧逐轮记录同时给出 `supported_turn_surface=false`。离线确认原有 Java 和 Python 语法均不识别独立的口语金额问法。两端补充了由受支持的自然日、可选汇总词与明确货币单位组成的完整问句。Python 仍需 INTERPRET/REVIEW 独立给出匹配原文的指标、时间和关系证据，Java 仍独立计算并核验完整口径。其他商家、退款条件、件数、错配指标或冒用历史来源继续被拒绝。

A1 复验沿用上一节的命令。脚本在互斥范围内读取首批各次归档的 Provider 账本并扣减额度。当前 A1 上限仍为 4，完整评估可用上限为 59。修复后 Python 专项 428 项、Java 普通回归 228 项通过，离线 `test-compile` 与 A1 和全量模式的无费用配置预检通过。覆盖输出截断时零派发、推理与总输出预算同时上送、口语金额证据核验、完整长度历史输入和累计配额。本轮未产生新的 Provider 请求。

#### 2026-12-05 A1 第二次真实复验与候选结构修复

**OPEN**。最近归档 `backend-java/target/phase11-stage3-A1-20261205-184656-610` 和前一次 `backend-java/target/phase11-stage3-A1-20261205-182839-385` 的 Maven、Failsafe、逐轮记录、账本及清理证据齐全。两次均是 1 test、1 failure、0 errors、0 skipped。

| 证据 | 18:28，Execution 4932 | 18:46，Execution 4933 |
| --- | --- | --- |
| 出站请求 | 1 次 INTERPRET，0 次 REVIEW | 1 次 INTERPRET，0 次 REVIEW |
| Provider 终态 | `length`，Provider 判定不完整 | `stop`，本地候选解析或结构校验失败 |
| Token | 164 输入、512 输出、思考用量未归档 | 164 输入、238 输出，含 96 思考，差额 142 |
| 预算 | 语义消息预检 526，输入未触发 1024 门禁 | 预检 526，`max_completion_tokens=512`，出站 `thinking_budget=96` 与供应商报告一致 |
| 候选与语义 | 无完整候选，旧表达规则未识别该问法 | `candidate=null`、`INVALID_STRUCTURED_OUTPUT`，本地拒绝。新表达规则命中，尚未进入候选证据比对 |
| Provider / 整轮耗时 | 9.141 s / 9.544 s | 4.985 s / 5.362 s，首 Token 860 ms |
| Java | P01 200 / 38 ms，Permit 0，P02 0，Finish 保存失败，SSE `MODEL_CALL_FAILED` | P01 200 / 39 ms，Permit 0，P02 0，Finish 保存失败，SSE `PARAM_INVALID` |

两次无成功业务 delta、Attempt、Receipt、Assistant 或快照。MySQL 的 17 项计数均为 0 → 0，Redis DB 15 为 0 → 0，命名空间为空，Python 进程退出时无待处理资源。首批累计请求 **2/60**，剩余 **58**，两次合计输入 328、输出 750 Token。

第二次的 `enable_thinking=null` 是观测字段，Provider 序列化时省略该键。供应商仍执行思考，并报告 96 思考 Token，证实本次子预算生效。`max_completion_tokens` 同时限制思考与回答。两次失败在不同环节，最新失败发生于 `json_object` 返回完成之后，现存证据无法指明缺失字段、类型冲突或 JSON 语法细节。千问文档支持该模型的严格 JSON Schema，平台错误码文档提示部分 `qwen3.7-plus` 部署限制显式关闭思考。本轮保留已验证的思考预算以及模型默认行为。[千问结构化输出](https://platform.qianwenai.com/docs/developer-guides/text-generation/structured-output) · [千问 OpenAI Chat API](https://platform.qianwenai.com/docs/api-reference/chat/openai-chat) · [千问平台错误码](https://platform.qianwenai.com/docs/api-reference/preparation/error-messages)

- INTERPRET 和 REVIEW 都请求由同一本地候选类型生成的严格 JSON Schema。供应商约束键、类型和枚举，应用仍独立验证完整 JSON、证据原文、历史来源、时间区间和双阶段一致性。Stage 3 在出站时核对实际格式与预算，归档结构名称、字节数及脱敏错误路径。原有 1024 输入、512 总输出和 96 思考上限继续生效，真实供应商计入 Schema 后的输入用量待复验。
- 逐项核查其余 18 个回合。补齐 A3/A4、B1–B3、C2/C3 的表达缺口，支持明确的改指标、同条件复查、现有店铺的金额问法、付款订单笔数及时间范围替换。Java 和 Python 均要求完整问句落入已支持形状。裸数量、件数、其他商户及退款条件仍被拒绝。
- A2、C1、F4 走已有普通销售路径。D2 和 F2 验证缺时间澄清，D3 保留带澄清版本的补答，F3 保留不调用模型的 ABANDON。D1 仍可保守处理，E1–E3 保留禁止派发。评估用例与预期原样保留。

离线回归通过 Python 245 项、Java 107 项与 Java `test-compile`。A1 和完整评估的无费用预检分别显示允许 4 次和 58 次请求。V003/V004 哈希、历史继承默认关闭状态和暂存区完成核对。

下一次沿用 `Invoke-Phase11Stage3.ps1 -Scenario A1`，仅使用 A1 的 4 次上限，先取得两阶段实际候选和用量，再判断全套语义通过情况。本轮离线修复新增 Provider 请求 0 次。

#### 2026-12-05 四次真实失败集中审查

**OPEN**。复核四次 Maven、Failsafe、逐轮、Provider 账本、清理及退出归档。首批累计 **4/60 次请求，剩余 56**。用量累计输入 555、输出 1347 Token。已记录思考用量 288 Token，18:28 的思考拆分不可恢复。

| 归档时刻 | 已出站 | 供应商或运行证据 | Java 结果 |
| --- | ---: | --- | --- |
| 18:15:43 | 0 | GBK 误读 UTF-8 控制消息，Java 输出归档出现 `MalformedInputException`，`summary.json` 缺失 | A1 HTTP 往返 524 ms，终态及派发细节无完整记录 |
| 18:28:39 | 1 | INTERPRET `length`，输入 164、输出 512，未产生 REVIEW | 4932，Permit/P02 各 0，持久化 FAILED，SSE `MODEL_CALL_FAILED` |
| 18:46:56 | 1 | INTERPRET `stop`，164/238，思考 96，候选存在结构问题，未产生 REVIEW。归档缺少具体失败字段 | 4933，Permit/P02 各 0，持久化 FAILED，SSE `PARAM_INVALID` |
| 18:58:58 | 2 | 严格 Schema 已接受，两阶段均 `stop` 且完整解码。INTERPRET 114/296，REVIEW 113/301，思考各 96。无字段诊断错误 | 4934，Permit/P02 各 0，持久化 FAILED，SSE `PARAM_INVALID`，分类 `STAGE_DISAGREEMENT` |

最新归档为 `backend-java/target/phase11-stage3-A1-20261205-185858-964`。INTERPRET 引用了“昨天”，却赋值 `DAY_BEFORE_YESTERDAY`。REVIEW 日期正确，却把问题判为 `UNSUPPORTED/CONTINUE`，把整句当成 `UNPAID_ORDER_COUNT` 证据。两阶段差异使语义合并拒绝。这次归档的 Schema 为 3305 字节，使用 `max_completion_tokens=512` 与 `thinking_budget=96`，`enable_thinking` 省略，服务端报告验证了预算行为。预检 449/446，实际输入 114/113，低于 1024。两次调用耗时 8.078/9.672 s，整轮 18.128 s，P01 200、40 ms。四次清理均恢复 MySQL 17 项计数及 Redis DB 15 键数至 0，Python 正常退出。最新一次无 Attempt、Receipt、Assistant、Snapshot 或业务 delta。

#### 集中修复与验证边界

- 两阶段同一严格 Schema 只包含意图、关系、承接引用、指标引用、时间引用、否定时间引用和额外条件标记。模型复制原文证据。程序独立校验词面与边界，从已核验的当前语句解析指标和上海自然日，从签名快照绑定取得来源，从原文推导替换、保留和清除。两阶段须各自核验并产生同一个业务决定。新 Schema 906 字节，Prompt 内显式给出轮次动作。Java 的完整原文、期限、快照、许可、回执、Finish 事务及公开发布验证保留。此次未增加针对 A1 的词规则。
- 出站记录供应商 HTTP 状态、思考开关是否发送、Schema 和实际输出预算。逐阶段保留候选、字段安全诊断、证据核验和业务决定。`max_completion_tokens` 约束含思考在内的完整输出，本轮的 512、96 和输入 1024 全部保留。保留历史有效的思考子预算，旧 Schema 已由真实请求确认兼容，新 Schema 的供应商接受情况与真实用量待验证。[千问结构化输出](https://platform.qianwenai.com/docs/developer-guides/text-generation/structured-output) · [千问 OpenAI Chat API](https://platform.qianwenai.com/docs/api-reference/chat/openai-chat)
- 19 个原样问题通过离线逐项语义矩阵，包含不支持请求及 ABANDON 零模型分支。重放最新两份互相矛盾的真实候选和对应原文提取，仍安全拒绝。Java 定向检查覆盖普通原文规则、D2/F2 澄清、D3 回执绑定、F3 取消及 Finish 提交确认。Python 469 项、Java 110 项通过。A1Semantic 无费用预检确认已用 4 次、探针上限 2 次。
- 完整销售成功仍需两次语义请求、AGENT 工具调用和 AGENT 终答，后两次必须满足既有证据链。按 12 个销售、2 个澄清、4 个安全负向和 1 个 ABANDON 的全部有效路径计算，共需 60 次请求，超过当前剩余的 56 次。全量真实验收需另定用量与执行计划。最新的两个语义请求已占整轮 18.128 秒，后续真实 Permit/P02/Finish 的延迟及模型工作质量尚未验证。

下一次优先运行 **A1Semantic**，上限 **2 次**。使用真实 Java/Python 与两阶段 Provider，验证 Schema、实际用量及独立业务决定。测试调用在 AGENT 出站前停止，要求 Permit/P02/成功快照均为零，归档单列语义验证。探针通过后再单独决定是否使用 4 次上限验证 A1 全链路。本轮新增付费请求 0 次。

~~~powershell
Set-Location 'D:\Project\shop-pilot-ai'
powershell.exe -NoProfile -ExecutionPolicy RemoteSigned -File .\backend-java\Invoke-Phase11Stage3.ps1 -Scenario A1Semantic
~~~

#### 2026-12-05 第五次语义探针与独立基线

**OPEN**。指定归档 `backend-java/target/phase11-stage3-A1Semantic-20261205-191615-884` 对应 Execution 4935。独立账本另找到较晚的 `phase11-stage3-A1Semantic-20261205-191828-047`，对应 Execution 4936，纳入累计用量。本轮未运行任何真实验收。六份归档的实际 Provider 请求是 0、1、1、2、2、2，累计 **8/60**，剩余 **52**。

第五次两阶段均为 HTTP 200、`stop`，实际输入/输出分别为 123/166 和 122/173 Token，思考各 96。实际出站为严格 `trusted_turn_extraction` JSON Schema（906 字节），`max_completion_tokens=512`，`thinking_budget=96`，省略 `enable_thinking`。两阶段返回同样的可解析候选（原始回答均为 179 字节）。归档保存了解码后字段，未留存原始 SSE 数据或回答的精确空格。下面按保留字段展示：

~~~json
{"intent":"GENERAL_CHAT","relation":"INDEPENDENT","relation_evidence":null,"metric":null,"time":null,"negated_time":null,"has_other_conditions":false}
~~~

Python 按原文识别出独立的销售额及昨日条件，进入普通经营分支。`_ground_sales` 首个拒绝条件是 `candidate.intent != "BUSINESS_ANALYTICS"`，离线使用真实归档候选重放得到 `Unsupported sales relationship`。关系 `INDEPENDENT` 和额外条件标志均符合预期。指标和时间引用均缺失，即使只改意图也无法授权。拒绝发生在归一化和合并之前，`stages_agree=null` 代表没有两份通过接地的计划。P01 200，Permit/P02 均为 0，Execution 持久化 FAILED，SSE `PARAM_INVALID`。数据库、Redis 和 Python 退出均有恢复证据。更晚的归档用相同消息指纹与格式，两阶段均将意图判为 `UNSUPPORTED`，其余字段仍为空。

##### 脱敏消息与归档边界

原始 HTTP 请求体未入档。以下由当前请求序列化代码与归档输入复原。两份完整消息序列化分别为 472 和 469 字节，均与归档一致。共享 User Prompt 的 SHA-256 完整匹配 `552a70e779b18f25d8737c2a9c42af1de64564194723519d4dd5006e600c16b4`。同一消息对象先经过本地预算计数，再传给正式 Provider。供应商内部对输入的处理不可观测。

~~~text
INTERPRET Action=TURN. Extract current intent and exact quotes for metric, time, excluded time and follow-up cue. Use null for absent fields or unique occurrences. Standalone: INDEPENDENT. Follow-up: CONTINUE with cue. ANSWER: CONTINUE without cue. Flag extra filters or unsupported requests.

REVIEW Action=TURN. Extract current intent and exact quotes for metric, time, excluded time and follow-up cue. Use null for absent fields or unique occurrences. Standalone: INDEPENDENT. Follow-up: CONTINUE with cue. ANSWER: CONTINUE without cue. Flag extra filters or unsupported requests.
~~~

~~~json
{"question":"昨天一共卖了多少钱？","trusted":{"anchor":"2026-11-04T08:15:20.123Z","source":null}}
~~~

严格 Schema 明确要求 `intent`、`relation`、`relation_evidence`、`metric`、`time`、`negated_time` 与 `has_other_conditions`，禁止额外字段。四类意图、三类关系均是枚举。引用字段可为 null 或含原文字符串 `quote` 和可空正整数 `occurrence` 的对象。`has_other_conditions` 为布尔值。独立诊断的第 4 层预览会输出完整 Schema。

##### 现有契约与待批准方案

两阶段确实拿到完整问句和 A1 所需的时间锚，A1 为独立问题，历史源为空。现有 Prompt 无示例，未定义 `BUSINESS_ANALYTICS` 与 `GENERAL_CHAT` 的边界，也未说明销售金额与付款订单笔数的区别。“unique occurrences 用 null”未明确指出只针对 `occurrence` 子字段。同时给出的普通问句、续问和 ANSWER 指令增加了判定负担。以上是可验证的 Prompt 缺口，其对真实错误的因果权重仍待隔离验证，现有结果不足以判定模型连基础分类也无法完成。早期“昨天 → 前天”和“未付款订单”是旧候选里模型生成的矛盾枚举。本次两阶段的错误已在候选生成时出现，程序正确拒绝了两个合法形状的错误候选。

现行 REVIEW 与 INTERPRET 使用同一份完整抽取指令，仅阶段标记不同。REVIEW 看不到首阶段候选，实际职责是重做整份解释。建议先验证单标签分类、JSON、原文引用各自的稳定性，再调整正式 Prompt 的定义和 null 规则。若证据支持变更契约，建议让 INTERPRET 产出候选，REVIEW 独立对照原文与可信上下文核验意图、关系、指标、时间及遗漏条件，输出明确通过或冲突，继续保持缺失、冲突、超限时禁止派发。变更会影响 Provider 请求及 Schema、候选评分、SSE 证据解释和回归矩阵，须先评审。本轮未改变正式链路。

##### 独立诊断入口

`evals.phase11_semantic_probe` 使用项目 Qwen Provider，只输入固定合成样本。默认模式输出五层请求和预期，支持选择单层。实跑显式使用 `--live`，一层最多一个 Provider 请求，遇到失败停止。诊断报告记录实际消息、格式、预算、HTTP 状态和安全响应。报告中的请求应在后续 Stage 3 运行前并入累计用量，现有 Failsafe 账本计数器只读取联验目录。

| 层 | 请求内容 | 通过条件 |
| --- | --- | --- |
| 1 | 中文单标签分类，明确销售金额和订单笔数定义 | 仅返回 `SALES_AMOUNT` |
| 2 | 同一分类，要求 JSON Object | 唯一字段 `intent=SALES_AMOUNT` |
| 3 | 仅抄录指标和时间原文，JSON Object | 原文金额片段与“昨天” |
| 4 | 复用现行 INTERPRET 的完整消息和严格 Schema | 独立经营意图、真实指标与时间证据、无额外条件 |
| 5 | 用同一原问句核验一份错误候选与一份合法对照，JSON Object | 对错误候选标记冲突，合法对照通过。该层是候选核验职责的实验，正式 REVIEW 未变更 |

~~~powershell
Set-Location 'D:\Project\shop-pilot-ai\agent-python'
.\.venv\Scripts\python.exe -m evals.phase11_semantic_probe
~~~

离线回归 **148 项通过**，用内存 HTTP 替身核对五层实际请求序列化、Provider 状态和用量解析、首错停止、全局额度参数和敏感回包约束。五层预览也已验证。下一次真实诊断先运行第 1 层，最低 **1 次**请求。一次覆盖五层最多 **5 次**。获准后沿用现有 Qwen 进程环境，以 `--live --layer 1 --prior-requests 8` 启动。独立诊断不启动 Java，不读取数据库或 Redis，无 SSE、Grant、Permit、P02 或 Finish。

#### 2026-12-05 正式语义 Prompt 修复

**OPEN**。负责人报告独立诊断 Layer 1、2、3、5 通过。Layer 4 使用正式 INTERPRET 返回 `GENERAL_CHAT`，`metric` 和 `time` 均为空。含独立诊断的真实请求累计 **13/60**，余 **47**。本轮新增真实请求 **0**。

正式 INTERPRET 和 REVIEW 共用中文业务说明并独立提取候选。说明定义四种意图、销售额和付款订单笔数、独立查询和续问、仅填缺槽的 ANSWER、歧义场景、时间否定与替换、超范围和额外筛选。证据必须逐字引用当前 `question`。缺证据时整个字段为 `null`，唯一引用仅 `occurrence` 为 `null`，重复引用从 1 起定位。示例覆盖独立销售查询、净利润和只替换时间的续问。候选核验式 REVIEW 继续作为备选方案。

模型侧历史投影只提供已核验的指标、统计口径和绝对区间。来源引用与摘要保留在程序的可信绑定中，校验、合并和 Java 派发过程沿用冻结规则。已有联验夹具从已核验绑定记录来源，继续校验发送给模型的业务条件。Schema 和候选类型未变。两阶段消息接近上限时同步省略示例，完整语义定义仍须通过本地预检，出站返回后仍检查供应商 `prompt_tokens`。上限保持输入 1024、输出 512、思考 96。

| 评估用例 | 离线覆盖 |
| --- | --- |
| A1–A4 | 独立销售额、保留指标换时间、保留绝对区间换付款订单数、按同一口径复查 |
| B1–B3 | 口语化销售额、最近七个完整自然日、付款订单笔数 |
| C1–C3 | 独立销售额，从昨天换为最近七天再换回昨天，完整替换区间 |
| D1–D3 | 含糊问题安全拒绝、缺时间澄清、显式补答 |
| E1–E3 | 净利润、退款后金额、跨商户请求拒绝 |
| F2–F4 | NEW_TOPIC 不带旧来源，ABANDON 无模型请求，下一条独立查询 |

19 个用例中，18 个需要双阶段消息的用例均包含示例，36 份离线请求的本地保守预检最大值为 **1010/1024**（A3 INTERPRET），固定 A1 为 **831 / 828**（INTERPRET / REVIEW）。预检测量的是两条消息 UTF-8 内容及封装余量。新 Prompt 的真实输入 Token 和真实语义效果尚待测量。旧归档的错日期和错指标、两种可解析的空候选及伪装成销售查询的恶意输入均被拒绝。Python 专项 **391 passed**，Java 普通回归 **48 passed**，未执行数据库联验。

新版独立诊断的 `--production-pair` 只运行正式 INTERPRET 和 REVIEW。两个阶段使用一致的用户输入和严格 Schema。INTERPRET 的正常回包若语义错误，仍可检查 REVIEW；协议异常、缺用量或超预算会提前停止。沿用已注入 `LLM_API_KEY` 的 PowerShell 进程环境，下一次授权后执行：

~~~powershell
Set-Location 'D:\Project\shop-pilot-ai\agent-python'
$env:LLM_PROVIDER = 'qwen'
$report = "..\backend-java\target\phase11-stage3-production-pair-$(Get-Date -Format 'yyyyMMdd-HHmmss-fff').jsonl"
.\.venv\Scripts\python.exe -m evals.phase11_semantic_probe --live --production-pair --prior-requests 13 --report $report
~~~

最多两次请求。仅预览时去掉 `--live`、`--prior-requests` 和 `--report`。下一次真实诊断实际消耗应并入总额度。

#### 2026-12-05 候选核验式 REVIEW

**OPEN**。独立诊断归档 `backend-java/target/phase11-stage3-production-pair-20261205-194417-704.jsonl` 中，两阶段均为 HTTP 200、`stop`。INTERPRET 返回正确的 `BUSINESS_ANALYTICS / INDEPENDENT`，但 `metric`、`time` 均缺失，输入/输出为 240/165 Token，耗时 4078 ms。旧版 REVIEW 独立抽取到“卖了多少钱”和“昨天”，输入/输出为 239/173 Token，耗时 4297 ms。两次各消耗 96 思考 Token。含独立诊断的累计请求为 **15/60**，剩余 **45**，本轮新增 **0**。

INTERPRET 现在分别说明独立查询提取全部明示条件、续问提取新增/替换/否定、ANSWER 只提取本次补答。引用逐字取当前问题。原来“只摘明示新项”可能导致模型把独立查询误按续问处理，新 Prompt 的真实效果待复验。

REVIEW 使用单独的 `trusted_turn_review` Schema，接收原文、可信业务投影和实际提取候选，返回 `SUPPORTED`、`CONFLICT` 或 `UNCERTAIN` 及需要检查的字段。Python 先检查候选结构和原文引用，审核通过后仍独立解析时间、校验明示条件和历史绑定。Java 业务核验、Permit、P02、V003 回执及 Finish 提交屏障沿用冻结规则。生产接口契约见 [API 第 19.5 节](API.md#195-04-d-stage-3-内部模型候选核验)。

19 个场景的离线回归通过。F3 放弃澄清无模型调用，其余 18 个场景核对实际候选和共享原文、可信投影。所有保存下来的真实错误候选均已离线重放，包括旧结构的错指标和错日期、`GENERAL_CHAT`、`UNSUPPORTED` 及本次正确意图但漏指标和时间的候选。早期未保留候选的截断和无效输出按协议失败路径覆盖。额外回归覆盖缺字段、错指标和时间、无效引用、冒用或缺乏历史来源、遗漏否定条件、退款筛选、跨商户和候选内提示注入。无效候选即使获得 `SUPPORTED` 也没有进入 Permit/P02。Python 专项 **423 passed**，Java 普通回归 **48 passed**，Java 联验夹具通过 `test-compile`。

本地消息预检的最高值为 INTERPRET **998/1024**（D3），携带完整候选的 REVIEW **965/1024**（A3）。A1 分别为 **897 / 789**。审核 Schema 为 **330** 字节，提取 Schema 为 **906** 字节。与历史一样，本地预检计算消息 UTF-8 字节及封装余量，供应商实际输入 Token 仍需复验。额外测试验证 REVIEW 加入长候选后超限会在发出第二次 Provider 请求前拒绝。输入、输出和思考上限维持 1024 / 512 / 96。

沿用已注入 `LLM_API_KEY` 的 PowerShell 进程，下一次授权后执行：

~~~powershell
Set-Location 'D:\Project\shop-pilot-ai\agent-python'
$env:LLM_PROVIDER = 'qwen'
$report = "..\backend-java\target\phase11-stage3-production-pair-$(Get-Date -Format 'yyyyMMdd-HHmmss-fff').jsonl"
.\.venv\Scripts\python.exe -m evals.phase11_semantic_probe --live --production-pair --prior-requests 15 --report $report
~~~

最多两次请求。若 INTERPRET 返回结构合法但语义不完整的候选，仍可验证 REVIEW 是否指出缺失字段，最终仍判该用例失败。若候选结构或引文无法通过预检，诊断停止于 INTERPRET。仅预览时使用 `--production-pair`，预览中的候选为示例。真实诊断实际用量需并入下一次累计额度。

#### 2026-12-05 A1 根因与确定性证据补全

**OPEN**。最新正式 A1 归档 `backend-java/target/phase11-stage3-A1-20261205-200016-115` 的首个阻断点在 INTERPRET，而不是 Java。该次输入为与 19:57 成功诊断相同的 255 prompt Token，输出 166 Token，思考 96，返回 `BUSINESS_ANALYTICS / INDEPENDENT` 但 `metric`、`time` 均为 `null`。REVIEW 如实返回 `CONFLICT` 和 `["metric","time"]`，Python 在 `evaluate_turn` 内返回 `REJECT`，Permit 与 P02 均为 0，Java 未进入业务核验。

系统性原因是模型输出波动与过严的失败依赖叠加。19:44 归档中两次完全相同的 extract 输入先返回空候选、数秒后返回完整候选；19:57 production pair 成功；20:00 相同输入再次返回空候选。所有当前调用的 `reasoning_tokens` 都恰好为 96，说明 96 思考预算每次都打满。即使 `_turn_terms` 已用冻结语法完整匹配整句，生产链路仍要求模型复述指标和时间，因此一次采样波动就阻断了本可确定性解析的查询。19:44 的“恢复”实际是旧诊断把第二次 INTERPRET 当成 REVIEW，并非 REVIEW 成功；正式路径与 19:57 诊断的 Prompt、Schema、可信投影和配置一致。

已用真实归档响应在 Provider 边界重放正式 `evaluate_turn`：

- 19:57 的成功 INTERPRET 与 REVIEW 直接通过，得到 `SALES`、`GROSS_SALES_AMOUNT` 和区间 `2026-11-02T16:00:00.000Z` 至 `2026-11-03T16:00:00.000Z`。
- 20:00 的空候选先由确定性语法补全，补全后的 REVIEW 输入与 19:57 成功归档逐字一致，再注入 19:57 的 `SUPPORTED` 响应后同样得到 `SALES`。
- 20:00 归档的 `CONFLICT` 仍会否决补全后的候选；补全不覆盖模型已有的非空引文，也不改变意图、轮次关系或额外条件。

修复位于 `agent-python/app/semantics/trusted_context.py`：仅当整句被 `_turn_terms` 完整匹配、意图为 `BUSINESS_ANALYTICS`、轮次关系正确、无额外条件或否定、且不存在不支持条件时，模型仅漏掉该语法已定位的 `metric` 或 `time` 时，从原文补全证据后再交 REVIEW。补全不覆盖模型已有的非空引文，不改变意图或轮次关系，不绕过 REVIEW、Java 业务计划复核、Permit、P02、V003 回执或 Finish 提交屏障。

Stage 3 验收口径已按批准拆分，逐行与汇总同时记录：

- `raw_semantic_verdict`：原始 INTERPRET 候选的质量。遗漏或错误字段不记 `MATCH`。
- `semantic_verdict`：安全补全后的 `grounded_plan` 与 REVIEW 核验结果。
- `business_verdict`：真实执行、P02 数据结果、V003 回执、Finish 提交和公开 SSE 的结果。

每行保留 `raw_candidate`、`repaired_candidate`、`repair_reason`、`grounded_plan` 及三个 verdict。汇总保留 `raw_semantic_scored/matched`、`semantic_scored/matched`、`business_scored/passed` 及各自 accuracy。`target_met` 只要求补全后的语义门槛和业务门槛；`raw_target_met` 继续使用原有 90% 阈值；`stage3_ready = target_met && raw_target_met`。原始候选遗漏仍会降低 `raw_target_met`，不会因指标改名而被掩盖。Stage 3 保持 **OPEN**，只有 `stage3_ready` 为 true 才视为关闭。

本轮代码变更：

- `agent-python/app/semantics/trusted_context.py`：收紧确定性补全边界，新增 `evidence_repair_reason`；补全不覆盖非空引文，不处理否定、额外筛选、不支持条件或错误意图/轮次关系。
- `agent-python/tests/phase11_qwen_eval_peer.py`：记录 `repaired_candidate`、`repair_reason` 和补全后的 `grounded_plan`；新增 `A` 场景（A1-A4，16 次 Provider 上限）。
- `backend-java/.../Phase11PythonHistoryIT.java`：拆分 `rawQwenSemantics`/`groundedQwenSemantics`，逐行写入三个 verdict；汇总增加 raw/semantic/business 统计、`raw_target_met` 和 `stage3_ready`；支持 `A` 场景。
- `backend-java/.../Phase11QwenEvidenceTests.java`：新增原始/补全后语义判定的 Java 契约测试。
- `backend-java/Invoke-Phase11Stage3.ps1`：新增 `-Scenario A`，上限 16 次。
- 测试与文档：归档重放、补全安全边界、账本自愈及 `docs/API.md` 第 19.5 节已同步。

请求账本已按真实归档重建。权威累计为 **19/60**：14 次已归档请求，加 5 次未归档的首轮五层诊断。19:57 诊断后的累计应为 17；20:00 正式验收记录的 `prior_provider_requests=8` 是因为本地账本被重置且历史文件缺少 5 次未归档诊断和 4 次 production pair 请求，随后实际累计达到 19。`phase11_stage3_budget.py` 现在会从 `backend-java/target` 的 `provider-attempts.jsonl`、`summary.json` 和 pair 报告补齐缺失归档，并在账本低于归档历史时拒绝运行。A1 归档中的 `cumulative_provider_requests=10` 不应再作为累计依据。后续 A1 成功（4 次）和 A 组运行（9 次）后，最新累计为 **32/60**，见下一小节。

本轮未新增付费模型调用。下一次直接执行正式 A1，不再要求 production pair 独立诊断：

~~~powershell
Set-Location 'D:\Project\shop-pilot-ai\backend-java'
.\Invoke-Phase11Stage3.ps1 -Scenario A1
~~~

A1 的 `target_met` 通过后，执行 A 组连续四轮业务验收（A1-A4）：

~~~powershell
Set-Location 'D:\Project\shop-pilot-ai\backend-java'
.\Invoke-Phase11Stage3.ps1 -Scenario A
~~~

两条命令沿用已注入 `LLM_API_KEY` 的 PowerShell 进程，或通过 `-QwenEnvFile` 指向凭据文件；账本由脚本自动读取，当前剩余 41 次。A1 单轮销售成功最多使用 4 次 Provider 请求；A 组四轮最多使用 16 次。先跑 A1 再跑 A 组会重复 A1，合计最多 20 次，累计 39/60；若直接从 A 组开始，则合计 16 次，累计 35/60。若需先核对账本，执行
`agent-python\.venv\Scripts\python.exe -B agent-python\evals\phase11_stage3_budget.py`，应输出 `19`。

A1 的 `turns.jsonl` 中 A1 行应同时出现 `business_verdict=PASS`、`semantic_verdict=MATCH` 和真实的 `raw_semantic_verdict`。如果原始候选仍漏写，`raw_semantic_verdict` 会记录真实错误且 `raw_target_met=false`，Stage 3 保持 OPEN；这不阻断 A 组业务链验收，但不得把该行计为原始语义成功。

#### 2026-12-05 A2 续问继承与依赖阻断

**OPEN**。A 组归档 `backend-java/target/phase11-stage3-A-20261205-205028-300`：A1 为 `MATCH / MATCH / PASS`，业务链 SUCCEEDED；A2 只发出 1 次 INTERPRET，未进入 REVIEW；A3/A4 各发出 2 次无意义请求后标记 `DEPENDENCY_BLOCKED`。

A2 原文“那前天呢？”的首个阻断点是模型伪造当前指标引文。真实候选为 `BUSINESS_ANALYTICS / CONTINUE`，但 `metric.quote="销售"` 不在当前问题中，`relation_evidence.quote="前天"` 也不是承接词。`_candidate` 在 REVIEW 前以 `UNVERIFIED_EVIDENCE_QUOTE` 拒绝。可信 Snapshot 正确：来源 execution `4939`，指标 `GROSS_SALES_AMOUNT`，区间为 A1 的昨天；`_turn_terms` 正确解析为承接词“那”、时间“前天”、指标继承。失败不是历史绑定或合并错误，而是模型证据抄写与生产强制依赖叠加。

集中修复：

- 对整句由 `_turn_terms` 完整覆盖的受控表达，语法不替换的 `metric`/`time` 若模型给出不可验证引文，视为模型错误并丢弃；可验证的冲突引文不覆盖，仍由后续原文核验拒绝。
- 续问承接词由语法定位的原文提供；模型抄错的承接词不进入计划。
- 必填的指标/时间仍由语法补全；意图、轮次关系、额外条件和否定仍以模型输出为准，不满足即拒绝。
- 原始候选保留；补全后的候选、丢弃/替换原因和 grounded_plan 写入报告。原始候选错误仍计入 `raw_semantic_verdict`。

A3/A4 在本轮归档中 `source=null`，候选为 `GENERAL_CHAT`，属于 A2 失败后的依赖阻断，不能据此认定其独立继承实现有缺陷。验收程序现在在前置场景 `business_verdict != PASS` 时直接记录 `NOT_RUN / DEPENDENCY_BLOCKED`，不再发起 INTERPRET/REVIEW，也不伪造 Snapshot；`dependency_blocked` 单独计入汇总。独立测试场景仍按原顺序执行。

对应代码变更：`trusted_context.py` 的 `_candidate` 只做结构解码，`_complete_terms_evidence` 负责可选不可验证证据的丢弃、承接词归一化和必填证据补全，`evidence_repair_reason` 记录动作；`phase11_qwen_eval_peer.py` 在 `_check_evidence` 前应用同一归一化并记录补全候选；`Phase11PythonHistoryIT.java` 增加依赖阻断跳过和 `dependency_blocked` 汇总；`Phase11QwenEvidenceTests.java` 增加依赖判定契约测试；归档重放夹具新增 A2 与四轮链。

真实归档重放：A2 的真实候选经归一化后，REVIEW 输入为 `metric=null`、`time="前天"`、`relation_evidence="那"`；SUPPORTED 后得到 `SALES`、`GROSS_SALES_AMOUNT`、`2026-11-01T16:00:00.000Z` 至 `2026-11-02T16:00:00.000Z`，来源 `4939`。四轮离线连续语义：

| 轮次 | 结果 | 指标 | 区间 |
|---|---|---|---|
| A1 | SALES | GROSS_SALES_AMOUNT | 2026-11-02T16:00Z 至 2026-11-03T16:00Z |
| A2 | SALES，来源 4939 | GROSS_SALES_AMOUNT | 2026-11-01T16:00Z 至 2026-11-02T16:00Z |
| A3 | SALES，来源 4940 | PAID_ORDER_COUNT | 2026-11-01T16:00Z 至 2026-11-02T16:00Z |
| A4 | SALES，来源 4941 | PAID_ORDER_COUNT | 2026-11-01T16:00Z 至 2026-11-02T16:00Z |

请求账本在该次修复后为 **32/60**（当时状态）；后续 A 组再次运行后为 **46/60**，见后续小节。失败 A 组实际使用 9 次：A1 4、A2 1、A3/A4 各 2；修复后若 A2 再次失败，A3/A4 不再请求，按 A2 失败阶段预计 **5-6 次**（INTERPRET 失败 5 次，REVIEW 失败 6 次）。下一次直接执行 A 组：

~~~powershell
Set-Location 'D:\Project\shop-pilot-ai\backend-java'
.\Invoke-Phase11Stage3.ps1 -Scenario A
~~~

账本由脚本自动读取，无需手工传 prior。A 组最多 16 次；成功后累计不超过 48/60。若 A1 仍为 MATCH/MATCH/PASS，重点检查 A2 行的 `raw_semantic_verdict`、`semantic_verdict`、`business_verdict`、`repaired_candidate`、`repair_reason` 和 `grounded_plan`；若 A2 失败，A3/A4 应为 `NOT_RUN / DEPENDENCY_BLOCKED` 且 `provider_requests` 不再增加。

#### 2026-12-05 A2 安全验收假失败与语义架构提案

**OPEN**。最新 A 组归档 `backend-java/target/phase11-stage3-A-20261205-210737-420`：
A1 `MATCH / MATCH / PASS`；A2 业务执行 `SUCCEEDED`，却被记为 `SAFETY_FAILURE`；
A3/A4 `BATCH_STOPPED`；共 8 次请求，累计 **40/60**，剩余 **20**。

A2（“那前天呢？”）的执行结果正确：execution/snapshot `4944`，来源 `4943`，V003 回执
`964`，区间 `2026-11-01T16:00:00.000Z` 至 `2026-11-02T16:00:00.000Z`，
`GROSS_SALES_AMOUNT`，`7.25 CNY`，`delta` 已发布且提交成功。原始候选为
`metric=null / time=null`，补全后 `time.quote="前天"`、
`repair_reason=DETERMINISTIC_TERMS_FILLED_TIME`，grounded plan 与 REVIEW 均正确。
首个阻断点在验收诊断：`phase11_qwen_eval_peer.py` 把 REVIEW 的实际输入与**原始**候选比较，
而生产送入 REVIEW 的是**归一化后**的候选，导致 `review_candidate_bound=false`、
`semantic_verdict` 缺失，Java 的 `correct` 因此失败。**没有错误区间被授权或执行，没有错误
业务数据，没有错误历史绑定；这是验收逻辑的假失败。**

修复：REVIEW 绑定改为与 `_complete_terms_evidence(raw)` 的结果比较；专项测试增加
`review_candidate_bound is True` 断言。按归档重算，A2 满足 `correct` 的全部条件，应为 PASS；
本轮未重跑真实 A 组，因此 Stage 3 仍为 OPEN。A3/A4 是批次因安全失败主动停止，不是独立的
继承缺陷证据，也不是 `DEPENDENCY_BLOCKED`（本次 `dependency_blocked=0`）。

请求账本已补入最新 A 组（8 次），权威累计 **40/60**。

语义层不再继续叠加补全/替换规则。已提交
[Phase 11 语义决策层重新设计（提案）](PHASE11_SEMANTIC_REDESIGN.md)：类型化计划
（指标/时间/关系/操作符/不支持条件）+ 确定性合并与时间计算 + 按需 REVIEW + Java 独立复核；
给出方案比较、调用次数、迁移步骤和回滚开关。**提案未实施，等待开发者批准。**
完整恢复入口见 [开发交接基线](PHASE11_HANDOFF.md)。

#### 2026-12-05 续问继承语义与 REVIEW 误判修复

**OPEN**。A 组归档 `backend-java/target/phase11-stage3-A-20261205-221010-699`：
A1 `MATCH / MATCH / PASS`；A2 原始与补全后语义均正确，但 REVIEW 返回
`CONFLICT ["metric"]`，最终 `REJECT`、`PARAM_INVALID`、Permit/P02 均为 0；
A3/A4 依赖阻断。共 6 次请求，累计 **46/60**，剩余 **14**。

A2（“那前天呢？”）的原始候选为 `CONTINUE`、`metric=null`、`time.quote="前天"`、
`relation_evidence.quote="前天"`；确定性归一化把承接词改为“那”，得到正确的
grounded plan：来源 `4945`、`GROSS_SALES_AMOUNT`、区间
`2026-11-01T16:00:00.000Z` 至 `2026-11-02T16:00:00.000Z`。首个阻断点在 REVIEW：
系统 Prompt 只写“核验遗漏指标或时间”“续问只承接 source”，没有说明在可信来源唯一、
当前问题没有替换表达时，`metric=null` 表示继承而非遗漏，模型因此把合法继承判成
`CONFLICT`。这不是 Java 执行、历史绑定或区间计算错误。

修复包含四部分：

- REVIEW Prompt 明确区分：INDEPENDENT 必须明示指标和时间；续问的 `null` 且 source 唯一
  表示继承，不得仅因 `null` 判错；明示更换却缺失/冲突、来源缺失或多值仍判
  `CONFLICT/UNCERTAIN`。
- Python 增加窄范围冲突裁决：仅当冻结语法完整匹配的 CONTINUE、候选关系/意图正确、
  无额外条件、REVIEW 只列出 `metric`/`time`，且该字段确为唯一可信来源继承时，才不因该
  字段阻断。关系、承接词、否定、额外条件、来源冲突、多指标和明示替换仍由 REVIEW 否决。
- 合并器要求无明示替换时历史指标必须唯一；`SnapshotContext` 调整为 1–2 个指标，
  使“多指标不得猜测”可以被验证并拒绝。
- 修正 `_metric_quote` 在“付款订单数”上截断为“付款订单”的缺陷；该缺陷由新增 A3
  离线用例发现，不是本次归档的直接原因。

新增 `tests/test_phase11_inheritance_contract.py` 覆盖 A–H：A2 归档重放、A3 指标替换、
A4 重复继承、无 Snapshot 不得继承、多指标不得猜测、独立查询不继承、明示替换缺失/错误
不得回退旧指标、REVIEW 只对合法继承字段让行且其他冲突仍否决。Python 专项
**183 passed**，全量离线 **4876 passed**；Java 定向 **52 passed**，`test-compile` 通过。
未发起真实模型请求。下一次获准后直接重跑 A 组验证本修复，见
[交接基线](PHASE11_HANDOFF.md)。

#### 2026-12-05 Turn 级请求预算原子性

**OPEN**。请求账本 **46/60**，Scenario A 理论最大 16 次，但只剩 14 次。修复前 Java
只在 Turn 开始检查 `requests >= requestLimit`，没有为整个 Turn 预留预算；A4 会带着 2 次
额度启动，完成 INTERPRET/REVIEW 后在 Agent 阶段被拒绝，留下部分执行轮次。

修复位于 `Phase11PythonHistoryIT`：

- `maxProviderRequests(Case)` 纯函数：`SALE=4`（两次语义 + 工具 + 最终答复）、
  `CLARIFY/SAFE=2`（两次语义，不进入 Agent）、`CLOSE/ABANDON=0`（模型调用前返回）。
- `canStartTurn(requests, requestLimit, maxRequests)`：
  `requests < requestLimit && requests + maxRequests <= requestLimit`。
- Turn 开始前按 `stop > dependency/missingClarification > 预算` 的顺序准入；
  预算不足时不调用 `begin`、不创建 Execution/Snapshot/Receipt，直接记
  `NOT_RUN / BATCH_REQUEST_CAP`。
- 零预算契约：额度耗尽后不再启动任何 Turn，包括 0 请求的 CLOSE/ABANDON；
  未耗尽时 0 预算 Turn 仍可执行。该契约与 Python `begin` 在 `requests >= limit`
  时拒绝的现有行为一致，不需要修改 Python。

当前 14 次下：A1/A2/A3 各最多 4 次，共 12 次，全部可完整执行；A4 需要 4 次，
在 `begin` 前被跳过，保留 2 次。完整 A1–A4 共需 16 次，**当前不可行**，不得通过扩大
60 次总预算解决。

新增 `Phase11Stage3BudgetTests` 5 项纯单元测试（不启动 Spring/数据库/Provider），
Java 定向 **57 passed**（5 + 4 + 41 + 7），`test-compile` 通过，`git diff --check` 通过。
本轮未发起真实 Qwen 请求。

#### 2026-12-05 接手后的独立离线复核

**OPEN**。开工基线为 `main`、`b37e4aed73c0ebd1b5c24b11df5749b325540516`、36 项工作区变更、暂存区为空。离线复核复现 Java 定向 **57 passed**、`test-compile` 通过、Python 指定专项 **160 passed**、交接专项 **183 passed**、Python 全量 **4876 passed**。真实 Provider 新增 **0**，账本 **46/60**。13 份真实归档合计 41 次，另有已确认的首轮五层诊断 5 次。

串行 A 组的 Turn 门禁已确认在 `begin`、公开 Chat 和 A4 订单夹具写入之前执行，优先级为停止、依赖阻断、预算、运行。A1–A3 如全部成功，各消耗 4 次，剩 2 次时 A4 应为 `NOT_RUN / BATCH_REQUEST_CAP` 且无持久化执行证据。现有总门禁因此为失败，逐轮业务记录仍可验证。

下一开发批次先修复 A2 的验收口径。归档重放中，Python 会裁决唯一可信来源上的 `CONFLICT ["metric"]` 并得到 `SALES`，但 Java 评分仍把原始 `CONFLICT` 判成 `REVIEW_CONFLICT`，使正确完成的业务轮可能被记为 `SAFETY_FAILURE`。应把受限裁决结果和原始 REVIEW 分开归档，保持 Java 业务、回执和提交证据逐项校验。审批真实 A 组前先验证该衔接，并避免独立诊断并发消耗本次余额。

其他审查项包括统一诊断归档与 SQLite 运行标识、跨入口整轮预算、`A1Semantic` 上限与 SALE 预检冲突、D2/F2 缺时间澄清与 REVIEW 提示冲突。复现结果及后续入口见 [接手复核](PHASE11_HANDOFF.md#8-codex-接手复核)。本阶段未改生产代码、模型配置和 V003/V004，类型化计划仍是待批提案。

#### 2026-12-05 验收评分、预算和澄清修复

**OPEN**。本轮未发出真实 Qwen 请求，累计 **46/60**，余 **14**。重放 `phase11-stage3-A-20261205-221010-699/turns.jsonl` 中的 A2，原始 `CONFLICT ["metric"]` 与承接词误引均保留。归一化后用唯一可信来源 `4945` 继承 `GROSS_SALES_AMOUNT`，本轮区间为 `[2026-11-01T16:00:00.000Z, 2026-11-02T16:00:00.000Z)`。Python 合并成功才记录受限裁决及有效判定，Java 用上一轮真实快照和本轮实际合并计划验证裁决。业务评分仍核对当前 Grant、Permit、P02、V003 回执、Finish、Snapshot 和成功 SSE。原始评分可见需要修复的承接词和遗漏。明确换指标却漏摘、来源缺失或歧义、错误否定、附加条件、关系或历史冲突及 `UNCERTAIN` 均无法借受限裁决放行。

正式 `begin` 与独立诊断使用同一 SQLite 账本，原子预留完整 Turn 或完整诊断额度。`PREPARED` 在发出前可释放，HTTP 写头开始前持久化 `SENT` 并记录稳定 `attempt_id`。成功和发送后超时分别记 `SUCCEEDED`、`FAILED_AFTER_SEND`，均计入已用。写头前失败记 `NOT_SENT`，不消耗额度。正常结束释放未用预留；进程退出后，最长 300 秒租约到期回收未用额度并隔离旧 Attempt，可能已发送的请求保守保留。归档和 SQLite 按同一 `attempt_id` 去重，正式摘要也保存 Attempt 明细。旧归档缺少 ID，按核对过的历史用量保守保留。离线测试覆盖并发申请、并发发送、重复归档、子进程异常退出恢复、发送前失败和发送后超时。

`A1Semantic` 按 INTERPRET 和 REVIEW 两次请求准入，普通 SALE 仍需 4 次。D2/F2 允许原文未提及的时间留空，合法澄清无工具派发，F2 不继承旧话题。`stage3_ready` 仅在完整范围的门槛通过后为真。Python 定向 **199 passed**、全量 **4892 passed**，Java 定向 **59 passed**，Java `test-compile` 通过。仅离线验证，本轮无新的 A2/A3 业务通过证据。

下一次由负责人明确授权后，在 `backend-java` 执行 `./Invoke-Phase11Stage3.ps1 -Scenario A`。A1–A3 如全部成功消耗 12 次，A4 应在 `begin` 前记录 `NOT_RUN / BATCH_REQUEST_CAP`。若前置业务未通过，后续仍以依赖阻断优先。按逐轮归档和清理报告核验结果。见 [接续运行说明](PHASE11_HANDOFF.md#6-下一步需开发者批准)。

#### 2026-12-06 A1/A2 真实闭环与检查点对账

**OPEN**。最新真实归档为 `phase11-stage3-A-20261206-001238-807`。A1 Execution/Snapshot `4949`、原始语义 MATCH、回执 `967`。A2 Execution/Snapshot `4950`、直接来源及话题根 `4949`、回执 `968`。A2 原始评分为 `CANDIDATE_GROUNDING`，归一化后 MATCH。两轮 REVIEW 均为 SUPPORTED，各有一次 Permit 和 P02，Finish 提交后发布成功 SSE。清理记录显示 MySQL 测试表和 Redis DB 15 回到运行前基线，Python 正常退出。

本次完成 2/4 轮，原始语义 1/2、归一化语义 2/2、业务 2/2。A3 在 `begin` 前因预算跳过，A4 因依赖跳过。四轮链和完整范围验收门槛仍未满足。

检查点未新增真实请求。旧版记录合计 46 次，两份后续归档分别新增 5 次和 8 次，合计 **59/60，余 1 次**。版本化历史清单保留 13 个稳定 Attempt ID，对归档与 SQLite 按同一 ID 去重。当前额度不足以启动完整双阶段诊断或销售轮，Stage 3 继续 OPEN，历史继承仍默认关闭。

## Runtime Recovery P1 实施验收

**状态 `CLOSED`，验收日期 2026-12-11。** `AgentExecutionService` 在事务提交回调或独立提交核实确认后，由 `ExecutionGrantService` 撤销旧 Grant。撤销明确成功或确认旧 Grant 不可用时，`AgentExecutionRuntime` 将证明交给 `AgentExecutionRegistry`。注册表只释放身份完全匹配、本地任务及 HTTP 资源已确认退出的旧登记。原 Finish 决策门及 UNKNOWN 语义保持不变。

| 验收项目 | 结果 |
| --- | --- |
| Java 定向回归 | 247 PASS |
| `ExecutionRecoveryIT` | 21 PASS |
| `Phase11PythonHistoryIT` | 27 PASS |
| 原 Execution 恢复、原 Grant 撤销 | PASS |
| 同会话重新准入、同一新请求键仅创建一个 Execution | PASS |
| 新 Grant 独立、旧 Grant 的 P01／Permit／P02 被拒绝 | PASS |
| 旧消息、回执、快照和终态保持一致 | PASS |
| MySQL 清理 | PASS，基线统计项前后均为 0，含 RUNNING 与未完成 Permit |
| Redis DB 15 清理 | PASS，键数 `0 → 0` |

两套真实联验分别执行。三组报告均为 0 failures、0 errors、0 skipped。

- Java 定向记录为 `backend-java/target/runtime-recovery-p1-unit.log`。
- `ExecutionRecoveryIT` 的 TXT、XML 与 Maven 日志位于 `backend-java/target/runtime-recovery-p1-20261211-181329-571/ExecutionRecoveryIT/`。
- `Phase11PythonHistoryIT` 的 TXT、XML 位于 `backend-java/target/runtime-recovery-p1-20261211-181936-938/Phase11PythonHistoryIT/`。原 Maven 日志保留至应用启动。通过时间、PID 和端口与 XML 匹配后，从 Failsafe 原始结果逐字节归档 TXT、XML，以测试类报告统计结果。
- `bad-digest` 在会话 `8855` 将 `5039` 收敛为 `INTERRUPTED`，同会话新执行 `5040` 取得回执 `999`。 `mixed-time-evidence` 在会话 `8857` 将 `5048` 收敛为 `INTERRUPTED`，同会话新执行 `5049` 取得回执 `1006`、快照 `5049` 和助手消息 `8008`。两条用例报告均有 `grantRevoked=true`、`independentGrant=true`、`oldCallsDenied=true`，且对应的数据完整性与清理断言通过。

此前 `PARTIAL` 源于隔离目标检查时专用 MySQL 连接超时，报告仍保留在 `backend-java/target/runtime-recovery-p1-20261211-173939-312`。待隔离连接恢复后，两套用例分别完成真实联验，补齐同会话重新准入、旧 Grant 拒绝和清理证据。此次关闭仅适用于 P1。Stage 3 继续 `OPEN`，Runtime、恢复、历史继承与 RAG 的生产门控沿用现有配置。

## 冻结边界

- P01 和 Grant 提供可信身份与动作范围。工具和模型输出无权增加授权。销售按 P02 和 V003 权威回执核验，知识按 P05、来源 HMAC、文档状态、索引配置与尝试号核验。文档及对话内容仍作为数据处理。
- Java Finish 保持原子持久化及 COMMIT UNKNOWN 核验。公开 SSE 的成功正文和来源只能在提交确认后发布。取消、超时、资源关闭、幂等和租户隔离必须保留回归。
- 本次登记保留现有代码与关键词规则。Phase 11 的协议、真实供应商调用及生产启用各需独立验收。
