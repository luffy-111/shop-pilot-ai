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

## 冻结边界

- P01 和 Grant 提供可信身份与动作范围。工具和模型输出无权增加授权。销售按 P02 和 V003 权威回执核验，知识按 P05、来源 HMAC、文档状态、索引配置与尝试号核验。文档及对话内容仍作为数据处理。
- Java Finish 保持原子持久化及 COMMIT UNKNOWN 核验。公开 SSE 的成功正文和来源只能在提交确认后发布。取消、超时、资源关闭、幂等和租户隔离必须保留回归。
- 本次登记保留现有代码与关键词规则。Phase 11 的协议、真实供应商调用及生产启用各需独立验收。
