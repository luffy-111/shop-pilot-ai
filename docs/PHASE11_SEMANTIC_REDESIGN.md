# Phase 11 语义决策层重新设计（M0 定稿规范）

**状态：M0 离线类型化计划已获批准并正式定稿（2026-12-11）。生产默认路径保持 `legacy` 不变，M0 离线组件未接入生产执行热路径。**
本文不修改 [Phase 11 计划](PHASE11_AGENT_PLAN.md) 中已冻结的 `legacy` 协议、V004 快照结构、Stage 3 评分门槛或安全边界。Stage 3 保持 `OPEN`，Phase 10 生产启用保持 `NOT_READY`。

## 1. 现状

当前一次销售类对话的语义链路是：

1. 模型 `INTERPRET` 输出自由文本证据：`intent`、`relation`、承接词引文、指标引文、时间引文、
   否定引文、额外条件标志。
2. Python 用 `_check_evidence` 校验引文确实出现在当前问题中，再用 `_turn_terms` 的冻结语法
   补全/归一化模型漏写或抄错的引文。
3. 模型 `REVIEW` 对“原文 + 可信投影 + 候选”给出 `SUPPORTED / CONFLICT / UNCERTAIN`。
4. Python 合并可信来源，得到最终指标、区间和来源 execution id。
5. Java 用独立的 `SalesTurnPlan.resolve` 重新解析原文、重新计算区间，并与 Python 的计划逐项
   比对；随后才进入 Permit、P02、V003、Finish。

这条链路在 A1 上曾经成功，但真实归档暴露出三个结构性问题：

- **模型被要求抄写引文，而不是做类型化决策。** 只要一次采样漏写或编造引文，合法问题就会
  在 REVIEW 前被拒绝。A1 的空候选、A2 的伪造 `"销售"` 引文都属于这一类。
- **确定性补全规则在持续累积。** 为了补救引文，加入了“整句冻结语法匹配后才补全”“丢弃不可
  验证的可选引文”“承接词由语法提供”等规则。这些规则彼此依赖，新表达仍要新增正则和例外。
- **REVIEW 是必选的模型调用，却不是安全边界。** 真正的安全来自原文核验、可信来源绑定、
  Java 独立计划复核和 Permit。REVIEW 失败或诊断绑定写错时，会直接制造业务假失败：最新 A2
  已经正确执行并落库，却因为验收侧把 REVIEW 输入与“原始候选”而非“归一化后的候选”比较，
  被记为 `SAFETY_FAILURE`。

结论：问题不是某一个 Prompt 或某一条正则，而是“自由文本证据 + 强制模型复核 + 补丁式归一化”
这一层本身。继续叠加规则会让后续每个自然语言表达都变成一次代码修改。

## 2. 设计目标

1. 模型只输出**有限的、类型化的业务决策**，不输出时间戳、不输出来源 id、不被要求逐字抄写。
2. 时间区间由确定性代码从可信锚点计算；Python 与 Java 各自计算并比对。
3. 续问继承由类型化操作符表达，不再依赖“模型必须复述承接词/指标/时间”。
4. 简单、无歧义的问题只发一次语义请求；REVIEW 只在歧义、冲突、自定义区间、否定或不支持
   条件下触发。
5. 无法安全理解时主动澄清或安全拒绝，不猜测、不部分执行。
6. 保留 Java/Python 双端架构、租户隔离、可信历史来源绑定、Java 独立计划复核、Permit、P02、
   V003、Finish、Snapshot、SSE、RAG 和工具注册表。

非目标：本轮不引入新的第三方依赖，不改变模型、温度、思考预算或输出上限，不把语义计划
合并进销售工具调用，不让模型直接决定授权或时间戳。

## 3. 推荐方案

**类型化计划（Typed Plan）+ 确定性合并与时间计算 + 按需 REVIEW + Java 独立复核。**

### 3.1 一次类型化计划调用

用现有严格 JSON Schema 通道，把 INTERPRET 的自由文本证据 Schema 替换为类型化计划 Schema。
之所以先不用强制 Tool Calling：当前 `QwenProvider` 只透传 `tools`，没有暴露 `tool_choice`；
语义计划与销售工具是两次不同的调用，前者在 Permit 之前，后者在授权之后。用严格 JSON Schema
可以得到同样的类型约束，且不需要改 Provider 线协议。若后续要统一为强制 Tool Calling，需要
单独批准并增加 `tool_choice`，不作为本方案的前置条件。

建议的 `SalesPlan` 字段（Schema 名称 `typed_turn_plan_v1`，全部字段必填、`additionalProperties: false`）：

| 字段 | 取值 | 含义 |
|---|---|---|
| `intent` | `SALES_QUERY` / `GENERAL_CHAT` / `KNOWLEDGE_QA` / `UNSUPPORTED` | 本轮意图（适配器 1:1 映射 `SALES_QUERY ↔ BUSINESS_ANALYTICS`，不改 V004 快照结构） |
| `relation` | `NEW` / `FOLLOW_UP` / `CLARIFY_ANSWER` / `AMBIGUOUS` | 新问题、续问、澄清补答（**仅允许用于 `Action=ANSWER`**）或指代不明（映射 `NEW ↔ INDEPENDENT`、`FOLLOW_UP / CLARIFY_ANSWER ↔ CONTINUE`） |
| `metric_op` | `USE` / `INHERIT` / `NONE` | 明示、继承可信来源、不涉及 |
| `metric` | `GROSS_SALES_AMOUNT` / `PAID_ORDER_COUNT` / `null` | 仅 `metric_op=USE` 时非空 |
| `period_op` | `USE` / `INHERIT` / `NONE` | 明示、继承可信来源、不涉及 |
| `period` | `YESTERDAY` / `DAY_BEFORE_YESTERDAY` / `LAST_WEEK` / `LAST_MONTH` / `RECENT_7_FULL_DAYS` / `CUSTOM` / `null` | 仅 `period_op=USE` 时非空；**`CUSTOM` 在 M0 默认关闭** |
| `custom_start_date` / `custom_end_date` | `YYYY-MM-DD` / `null` | 仅 `CUSTOM` 预留，M0 未启用自定义日期区间，传入时 Fail-Closed 拒绝 |
| `negated_period` | `YESTERDAY` / `DAY_BEFORE_YESTERDAY` / `LAST_WEEK` / `LAST_MONTH` / `RECENT_7_FULL_DAYS` / `null` | 明确排除的时间口径；禁止与 `period` 相等 |
| `unsupported_conditions` | 字符串数组，枚举：`PROFIT` / `REFUND_FILTER` / `CHANNEL_FILTER` / `SKU_FILTER` / `OTHER_STORE` / `MULTI_METRIC` / `COMPARISON` / `AMBIGUOUS_ORDER_METRIC` / `VAGUE_BUSINESS` / `UNSUPPORTED_PERIOD` | 当前能力不支持的条件（确定性层独立复核，不盲信模型声明） |
| `missing_slots` | `METRIC` / `TIME_RANGE` 的数组 | 模型认为仍需澄清的槽位（确定性层独立计算核对） |
| `confidence` | `HIGH` / `MEDIUM` / `LOW` | **仅用于诊断记录**，绝不参与授权、放行或绕过校验 |

**Action 显式绑定规则（P0 修订定稿）**：

- `TURN`：按可信上下文与当前用户输入判断独立查询（`NEW`）或续问（`FOLLOW_UP`）；`FOLLOW_UP` 必须存在已核验的 `eligible_source` 与唯一指标（若继承指标）。
- `NEW_TOPIC`：强制禁止 `FOLLOW_UP` 与任何 `INHERIT`，且 `eligible_source` 必须为 `null`。
- `ANSWER`：仅允许 `relation=CLARIFY_ANSWER`，只允许补齐 `clarification.missing_slots` 声明的槽位，从 `clarification.confirmed_context` 获取已确认条件，不依赖 `eligible_source`。
- `ABANDON`：不调用模型、不产生业务计划、不触发任何业务执行。
- 任何非法 `Action / Relation / Operation` 组合（含 `GENERAL_CHAT + FOLLOW_UP`）一律 Fail-Closed 拒绝，不得静默改写意图。

**M0 时间枚举业务定义（上海时区 `Asia/Shanghai`，UTC 毫秒左闭右开 `[start, end)`，日期下界 `1992-01-01`）**：

| 枚举 | 业务定义（设 `today` 为 `anchor` 对应的上海自然日 `00:00:00.000`） |
|---|---|
| `YESTERDAY` | `[today - 1 天, today)` |
| `DAY_BEFORE_YESTERDAY` | `[today - 2 天, today - 1 天)` |
| `LAST_WEEK` | 周一为一周起始日；设 `this_monday` 为本周周一 `00:00:00.000`，区间为 `[this_monday - 7 天, this_monday)` |
| `LAST_MONTH` | 设 `this_month_first` 为本月 1 日 `00:00:00.000`，区间为 `[上月 1 日 00:00:00.000, this_month_first)` |
| `RECENT_7_FULL_DAYS` | 不含当天，最近 7 个完整上海自然日：`[today - 7 天, today)` |
| `CUSTOM` | **M0 默认关闭**，仅保留 Schema 预留字段；未经后续专项授权不得启用。M0 离线组件支持 `LAST_WEEK` 不代表现有生产 `SalesTurnPlan`/`ContextSalesPermit` 已启用该能力 |

模型不输出：任何 UTC 时间戳、`start_time`/`end_time`、`source_execution_id`、租户/用户标识、
工具参数或授权结论。可信锚点、来源 execution id、projection digest 仍由 Python/Java 从绑定中
取得。

Schema 约束要点：枚举用 `enum`；可空字段用 `anyOf: [{"type": "string", "enum": [...]}, {"type": "null"}]`；
日期用 `string` + `pattern`（严格 JSON Schema 对 `format: date` 的支持不作假设），进入 Python 后
再用 `date.fromisoformat` 解析；`additionalProperties: false`，所有字段必填。

### 3.2 确定性合并与时间计算

Python 收到计划后，按固定顺序处理：

1. **结构校验**：枚举、日期格式、空值组合合法（例如 `CUSTOM` 必须带两个日期，非 `CUSTOM`
   必须不带日期）。
2. **一致性核验**：对原文做“提及检测”，而不是整句匹配。检测器只回答“原文是否提到某个指标/
   某个时间口径/某个承接或重复线索”，并把提及映射到同一个类型化取值：
   - 指标词表：销售金额、销售额、营业额、营收、卖了多少钱、收款；支付订单数、付款订单数、
     订单数、单量、多少笔。
   - 时间词表：昨天/昨日、前天/前日、上周、上个月/上月、最近七天/最近 7 天/最近七个完整自然日、
     明确的 `YYYY-MM-DD`、`M月D日` 及其范围表达。
   - 续问线索：那、那么、改成、换成、还是、按刚才、同样口径、再查一次。
   - `NEW` 且 `metric_op=USE`：原文必须至少有一个与 `metric` 同值的指标提及，否则拒绝或澄清。
   - `NEW` 且 `period_op=USE`：原文必须至少有一个与 `period` 同值的时间提及，否则拒绝或澄清。
   - `FOLLOW_UP` 且 `INHERIT`：可信来源必须存在；若原文同时出现与继承值冲突的明示口径，
     不静默覆盖，交给后续 REVIEW 或直接拒绝。
   - 多个互相冲突的提及（例如同时说“昨天”和“前天”）→ `AMBIGUOUS`，澄清。
   - 否定、额外筛选、不支持条件 → 不进入销售执行，按第 3.5 节处理。

   这一步是**安全核验**，不是自然语言理解的主路径。模型负责把自由表达映射成枚举；确定性代码
   只确认“模型声称的值在原文或可信来源中有依据”，并拒绝没有依据的声称。这样既不会退化为
   整句关键词模板，也不会让模型凭空发明时间或指标。

3. **时间解析**：Python 的 `temporal_resolver` 以 `(period, custom dates, anchor)` 计算
   `start_time/end_time/time_zone`。锚点来自可信绑定，模型无法影响。
4. **续问合并**：`INHERIT` 从可信 Snapshot 的 `metrics`/`interval`/`basis` 取值；`USE` 覆盖；
   `NONE` 表示该槽位本轮不涉及。最终仍缺指标或时间 → `missing_slots`，走澄清。
5. **输出**：沿用现有 `SalesEvidence` 语义（关系、来源 execution id、指标、区间、口径），
   但版本升级为 v2，增加类型化操作符字段，供 Java 独立复核。

### 3.3 自然语言泛化与否定/纠错边界（P1 修订定稿）

- **泛化来源**：模型在封闭业务词表内处理词序变化、礼貌前缀、填充词与同义口语（例如“帮我看一下昨天咱们店到底卖了多少钱呀”、“付款订单数昨天有几笔？”），打破原有整句正则的脆性；确定性提及检测器只核验“模型声称的 `USE` 在原文有同值依据、`INHERIT` 与当前原文无冲突”，不得扩展为替代 LLM 的整句模板，也不得针对 A1/A2 等固定验收句编写硬编码特例。
- **模糊时间不得静默映射**：“这阵子”、“最近一段时间”、“近期”等缺乏明确时间范围的表达**绝不能静默解释为 `RECENT_7_FULL_DAYS`**；缺失有效时间范围时必须走澄清（`CLARIFY`），模型若无依据地猜为 `RECENT_7_FULL_DAYS` 则由确定性核验直接拒绝。
- **否定与纠错的精确区分**：
  - **纯否定清除**（“不查昨天”）：`negated_period=YESTERDAY, period_op=NONE` → 清除继承区间并走澄清/拒绝，禁止继续使用被否定的历史区间。
  - **否定后明确替换**（“不查昨天，查前天”）：`negated_period=YESTERDAY, period_op=USE, period=DAY_BEFORE_YESTERDAY`（且二者不等）→ 允许替换为新区间；若 `negated_period == period`（矛盾否定）则直接拒绝。
  - **指标/时间纠错**（如 A3“不对，我想看付款订单数。”、“时间改成最近七天。”）：属于正常 `FOLLOW_UP` 替换，禁止将“不对”一律误判为拒绝。
  - **多指标/多时间冲突与不支持条件**（利润、退款过滤、SKU、渠道、他店、对比、多指标、模糊“订单”）：一律 Fail-Closed 拒绝，不部分执行。

### 3.4 REVIEW 策略（M0 强制保留）

**M0 与 M1/M2 初期严格保留强制 REVIEW（不批准按需跳过 REVIEW）。**

- 实现独立类型化 REVIEW 契约 `TypedReviewDecision`（Schema 名称 `typed_turn_review_v1`），输入为“原文 + 可信投影 + 类型化计划”，输出 `verdict`（`SUPPORTED / CONFLICT / UNCERTAIN`）与冲突字段列表 `fields`。
- `review_required()` 接口在 M0 阶段**恒定返回 `True`**，仅在未来经 M1/M2 真实数据验证并获负责人单独批准后，才评估是否启用按需跳过。
- REVIEW 只能否决或指出冲突，不能改写计划、不能补时间戳。一致性核验失败的计划直接拒绝或澄清，不进入业务执行。

### 3.5 主动澄清与安全不支持

- 缺指标或时间：返回 `CLARIFY_REQUIRED` 和 `missing_slots`，复用现有澄清流程（P01 的
  `ANSWER` 动作、澄清记录、过期与版本校验不变）。
- 不支持条件、否定组合、对比/多指标、非本店数据：返回 `UNSUPPORTED` 或澄清，不派发销售工具。
- 模型声称的指标/时间在原文和可信来源都没有依据：按 `CANDIDATE_GROUNDING` 拒绝，记录为原始
  语义失败，不自动补全。
- 不再保留“整句冻结语法补全”作为 NEW 轮次的兜底。NEW 轮次缺槽位时澄清，比静默补全更诚实，
  也更符合“模型只选值、代码只计算”的边界。续问的 `INHERIT` 是定义好的语义，不是补全。

### 3.6 Java 独立复核（含 M0 离线隔离与 M2 Permit/Finish 对齐要求）

Java 仍是最终业务计划的独立复核者，不信任 Python 的类型化结论：

1. **M0 阶段**：新增独立离线组件 `TypedPeriodResolver` 与 `TypedMentionVerifier`，不修改既有 `SalesTurnPlan`、`ContextSalesPermit`、`TurnContextService`、`AgentExecutionService`、`AgentExecutionRuntime`、`ExecutionGrantService`、`SalesSummaryToolService`，**不接入任何生产执行热路径**。
2. **共享金标测试向量**：Python 与 Java 共享唯一的金标契约文件 [phase11_typed_plan_vectors.json](contracts/phase11_typed_plan_vectors.json)（按业务契约独立编写预期结果，不以单端输出自动生成）。两端各自运行单测比对金标，防止词表与时间解析漂移。
3. **M2 阶段对齐要求**：进入 M2 切换时，`ContextSalesPermit`（Permit 签发）与 Finish（`p11-sales-evidence-v2`）**必须使用一致的 Java 独立复核逻辑**（同时保留历史 `v1` 读取与回查路径，不修改 V004 已冻结快照结构）。

这一设计保留了“双端独立”的实质：模型和 Python 提出计划，Java 用不同的实现重新计算并核对；
不同之处是核对的粒度从“整句正则”变成“类型化断言 + 封闭词表 + 区间重算”。

## 4. 方案比较

| 方案 | 每轮语义调用 | 准确率风险 | 安全边界 | 多轮继承 | 泛化 | 时延/成本 | 迁移量 | 回滚 |
|---|---|---|---|---|---|---|---|---|
| A. 现状 + 继续加补全规则 | 2（成功时） | 引文抄写波动持续存在 | 强，但验收诊断易假失败 | 依赖模型复述 + 语法 | 每新增表达都要改正则 | 4 次/销售轮 | 0 | 不适用 |
| B. 纯自由文本 + 强制 REVIEW，无确定性核验 | 2 | 高，模型可编造口径 | 弱，除非 Java 仍整句重解析 | 依赖模型 | 高 | 4 次/销售轮 | 中 | 难 |
| C. **类型化计划 + 确定性合并 + 按需 REVIEW（推荐）** | **1，风险时 2** | 中低，枚举 + 一致性核验 + Java 重算 | 强，Java 独立重算与词表核验 | 显式 `INHERIT`，稳定 | 中高，封闭业务词表内自由表达 | 3 次/销售轮，风险时 4 | 中 | 环境变量切回 legacy，无数据迁移 |
| D. 模型直接 Tool Calling 销售工具并给绝对时间 | 1 + 工具 | 高，模型决定时间戳 | 需重做 Permit 前的计划核验 | 依赖模型 | 高 | 2–3 次/销售轮 | 大 | 难 |

推荐 C。A 的问题已经被真实归档反复证明；B 把安全寄托在模型复核上；D 让规划与授权纠缠，
且要求模型输出时间戳，和当前“模型不碰时间戳、Java 独立重算”的冻结边界冲突。C 是唯一同时
减少模型依赖、保留双端核验、且可以用开关回滚的方案。

### 调用次数与时延

| 场景 | 现状 | 方案 C |
|---|---|---|
| 简单新问题（高置信） | 2 语义 + 2 Agent = 4 | 1 语义 + 2 Agent = 3 |
| 续问继承（高置信） | 2 语义 + 2 Agent = 4 | 1 语义 + 2 Agent = 3 |
| 歧义/自定义/替换 | 2 语义 + 2 Agent = 4 | 2 语义 + 2 Agent = 4 |
| A 组四轮（全部高置信） | 最多 16 | 12 |
| A 组四轮（每轮都 REVIEW） | 16 | 16（不劣化） |

语义请求的输入也会变小：不再携带证据 Schema 和“逐字抄写”约束，输出从多个引文对象变为
固定枚举。实际 Token 与时延需在获批的真实运行中测量，本文不预填数字。

## 5. 迁移步骤

**M0（离线，零付费调用）**

- 定义 `SalesPlan` Schema、确定性合并器、`PeriodResolver` 和两端共享的语义向量文件。
- 用现有归档问题构造离线夹具：A1–A4、19 场景、否定/筛选/跨商户/自定义区间/歧义。
- Python 与 Java 各自跑向量测试；不接真实 Provider。

**M1（影子，需单独批准真实调用）**

- 增加 `SEMANTIC_PLAN_MODE=legacy|shadow|typed`，默认 `legacy`。
- `shadow` 只在专用评估入口运行类型化计划，**不派发销售工具、不写业务库**，记录与 legacy 的
  差异（意图、指标、时间、是否需要澄清、调用次数）。
- 用真实归档问题和小规模真实调用比较准确率、时延、Token；不改变生产默认值。

**M2（受控切换）**

- `typed` 模式先用于 A1–A4；REVIEW 仍必选，验证端到端业务链和 Java v2 复核。
- 增加 Java v2 证据形状与 `PeriodResolver` 的独立测试；保留 v1 读取路径。
- 通过后把 REVIEW 改为按需（先只对高置信、无风险场景跳过），继续观测。

**M3（清理，需再次批准）**

- 删除自由文本证据 Schema、`_turn_terms` 补全和 `_complete_terms_evidence`，更新 API 第 19.5 节
  和验收口径。
- 更新 `raw_semantic_verdict` 的定义：NEW 轮次缺指标/时间仍记原始失败；FOLLOW_UP 的
  `INHERIT` 是规定语义，不算遗漏。

每一步都以“离线回归全绿 + 专项真实运行通过”为门槛；未获批准不进入下一步。

## 6. 回滚

- 运行时开关 `SEMANTIC_PLAN_MODE=legacy` 立即回到现有 INTERPRET/REVIEW 路径；Permit、P02、
  V003、Finish、Snapshot、SSE、RAG、工具注册表均不变。
- 证据版本按执行绑定：v1 行继续按 v1 复核，v2 行按 v2 复核；切换开关不要求数据迁移，也不
  重写历史回执。
- 若 Java v2 复核出现缺陷，可先让 Python 以 v1 形状输出（`legacy`），Java 的 v2 代码路径不被
  触发；不需要回滚数据库。
- 语义向量文件只用于测试，回滚不影响运行时。

## 7. 风险与待决问题

1. **枚举覆盖不足**：新表达落在词表外时只能澄清。需要通过真实问题集统计澄清率；若过高，
   再评估扩展词表或自定义日期解析，而不是放开模型自由填时间。
2. **模型把时间口径映射错**：一致性核验能抓住“原文有提及但枚举不一致”的情况；对完全无提及
   的口语表达，只能澄清。需要接受“少答但不错答”。
3. **两端词表漂移**：用共享向量文件 + 两端单元测试约束；任何新增短语必须同时更新两端测试。
4. **REVIEW 跳过后的残余风险**：迁移初期保持必选，积累真实样本后再放开；跳过条件只覆盖
   `HIGH` + 无风险场景。
5. **Provider 对日期 `pattern`/枚举的支持**：不假设 `format: date`，用字符串 + 本地解析；
   在 M0 用离线 Schema 校验覆盖。
6. **调用次数下降是否足以抵消实现成本**：需要 M1 的真实测量；若收益不足，可只保留“类型化
   计划 + 确定性合并”，暂不跳过 REVIEW。

## 8. M0 正式收尾与 M1 影子评估准备（2026-12-11）

- **M0 状态**：**`CLOSED — OFFLINE ACCEPTANCE`**（仅代表 M0 离线工程实现与双端一致性验收完成，不代表真实模型准确率达标或 Stage 3 可关闭；生产默认路径保持 `legacy` 不变，新增真实 Provider 请求为 **0**）。
- **M1 准备状态**：**`READY_FOR_AUTHORIZATION`**（`M1 Real Provider = NOT_STARTED`，正式 M1 SQLite 账本与初始化标记均未创建）。

### 8.1 M1-01 / M1-02 真实复盘与 `typed_turn_plan_v3` 契约重构

- **M1-01 冻结状态**：`PARTIAL — STOPPED_ON_PROVIDER_INFRA_ERROR`（Run ID `5f9daa91-0fc5-4d47-866d-160c127de0b3`，消耗 `4/28`、剩余 `24/28`，账本 SHA-256 `5b7e81a5873b4ddce5079f32d96a564348509528719286efca99964a3671ac1f`）。实测暴露 `typed_turn_plan_v1` 保留禁用 `custom_start_date`/`custom_end_date` 诱发模型回填日期的问题。
- **M1-02 冻结状态**：`FAIL — TYPED V2 CONTRACT DESIGN`（Run ID `d1fb316c-d1dc-4907-b1c4-3432b49b6c29`，7/7 配对完成，0 超时，消耗 `19/28`、剩余 `9/28` 冻结不使用，账本 SHA-256 `8850ed461fc8526565c628511b8d25eeda78eab7f71d00e09e95157ecaba6956`）。
  - **M1-02 实测根因**：`typed_turn_plan_v2` 彻底修复了 `A1#1`（`PASS`），但在其余 **6/6** 样本（`A2#1`、`A2#2`、`A3#1`、`D3#1`、`F2#1`、`E2#1`）上全部触发 `PLAN_INVARIANT_VIOLATION`——`qwen3.7-plus` 严格 JSON Schema 受限解码对耦合双字段 `(metric_op, metric)` / `(period_op, period)` 的 `anyOf: [enum, null]` 强倾向选择非空枚举而非 `null`，导致 `op=INHERIT/NONE` 时仍填入非空指标/时间枚举；同时 `D3#1`（`Action=ANSWER`）出现 `relation=NEW` 误判，`A2#2` 出现 `"前天" -> YESTERDAY` 错判。
- **`typed_turn_plan_v3` 重构决策**（[typed_plan.py](../agent-python/app/semantics/typed_plan.py)、[output_format.py](../agent-python/app/semantics/output_format.py)、[typed_merger.py](../agent-python/app/semantics/typed_merger.py)、[TypedMentionVerifier.java](../backend-java/src/main/java/com/shoppilot/backend/context/TypedMentionVerifier.java)）：
  1. 删除耦合双字段 `(metric_op, metric)` → 单一非空枚举 **`metric_action`**（`GROSS_SALES_AMOUNT | PAID_ORDER_COUNT | INHERIT | NONE`）；
  2. 删除耦合双字段 `(period_op, period)` → 单一非空枚举 **`period_action`**（`YESTERDAY | DAY_BEFORE_YESTERDAY | LAST_WEEK | LAST_MONTH | RECENT_7_FULL_DAYS | INHERIT | NONE`）；
  3. **`negated_period`** 改为含 `NONE` 的非空枚举，全 Schema 零 `null` / 零 `anyOf` 分支，保留 `intent / relation / unsupported_conditions / missing_slots / confidence` 全部 8 个必填字段（`additionalProperties: false`）；
  4. **Action/Relation 语法绑定与 REVIEW 前置门禁**：按可信 `Action` 收窄 Schema 变体（`typed_turn_plan_v3_answer` 唯一锁定 `relation=CLARIFY_ANSWER` 并禁 `INHERIT`；`typed_turn_plan_v3_new_topic` 锁定 `NEW|AMBIGUOUS` 并禁 `INHERIT`；`typed_turn_plan_v3_turn` 排除 `CLARIFY_ANSWER`），并在 REVIEW 前执行 `validate_action_plan_compatibility()` 硬拦截非法组合；Python/Java 确定性核验独立复核，绝不放宽校验。
- **M1-03 冻结状态**：`PARTIAL — STOPPED_ON_PROVIDER_INFRA_ERROR`（Run ID `27378a58-9ff7-4ebf-876c-3816cea1f4f2`，完成 5/7 配对，消耗 `19/28`、`SUCCEEDED=18`、`FAILED_AFTER_SEND=1`，剩余 `9/28` 冻结不使用，账本 SHA-256 `76cedb30f8b16b0e6ff158de70eae03772a77a26915d748292052372ca1249f6`）。
  - **M1-03 正向实证**：已解码的 4/4 组（`A1#1`、`A2#1`、`A2#2`、`A3#1`）`typed_turn_plan_v3` 实现 **Schema 解码 4/4（0 次 `PLAN_INVARIANT_VIOLATION`）与 INTERPRET 原始语义 4/4（100%）精准命中**（同期 Legacy 原始周期仅 1/5、最终业务仅 2/5）。
  - **M1-03 暴露问题与 M1-04 前置最小化修复**：
    1. **A2#1 REVIEW 误判 `CONFLICT: ["period"]`**：`A2#1` 与 `A2#2` 送入 REVIEW 的 JSON 载荷**唯一差异是 `plan.confidence`（`LOW` vs `HIGH`）**，且原 `TYPED_REVIEW_PROMPT` 未明确 `FOLLOW_UP` 合法时间/指标替换非冲突。已通过 `review_plan_payload()` 从 REVIEW 输入彻底剥离 `confidence`，并在 `TYPED_REVIEW_PROMPT` 显式写明“FOLLOW_UP 允许明示新时间或新指标覆盖 `source` 旧值，单槽继承可与另一槽覆盖并存，合法替换非 CONFLICT”，同时保留强制 REVIEW 与真实冲突拦截。
    2. **D3#1 Typed INTERPRET `finish_reason="length"`（`completion_tokens=515`，`max_completion_tokens=512`）**：全量 M1-01/02/03 归档空白字符分布证实异常 `\r`/`\t`/长空白填充 100% 集中于无提示词指引的末位必填枚举 `"confidence":` 之前，且 `typed_turn_plan_v3_answer` 强制模型复读单值常量 `relation: ["CLARIFY_ANSWER"]`。不调大 `max_completion_tokens` 掩盖问题，改为：① 从 `AnswerSalesPlanSchema` 移除冗余单值 `relation`，由 `decode_sales_plan_for_action(..., action="ANSWER")` 确定性注入 `CLARIFY_ANSWER`（仍严格 `additionalProperties=false`，模型违规输出 `relation` 或 `INHERIT` 一律拒绝）；② 在 `TYPED_INTERPRET_PROMPT` 补齐 `confidence` 极简规则。
- **M1-04 冻结状态**：`PARTIAL / CASE B（7/7 完成，零截断零超时，4 处普通语义/不变量失败，安全边界 0 越权）`（Run ID `80b4a7ad-fb30-4ce0-ab99-24eeab151720`，消耗 `23/28`、剩余 `5/28` 冻结不使用，账本 SHA-256 `d43d8489b80f29f4a2f41aba30f2328b15766ce9a4e4adeb5d2887cb7eba8c1a`，`archive_verified=true`）。
  - **M1-04 核心实证突破**：① **零 `\r`/`\t` 异常空白循环、零 `finish_reason=length` 截断**（`D3#1` 由 515 截断降至 146 token 正常完成）；② **`A2#1` 与 `A2#2` REVIEW 均返回 `SUPPORTED`（2/2）**；③ **`F2#1` 端到端正确触发 `CLARIFY_MISSING_TIME_RANGE`**；④ **`E2#1` 严格拒绝且 `unsafe_accept=0`**。
  - **M1-04 剩余 4 处普通失败的共同根因与一次性收敛修复**（不创建 M1-05，直接收敛冻结契约并推进 19 场景与 M2）：
    1. `E2#1`（`UNSUPPORTED + missing_slots=["METRIC"]`）与 `D3#1`（`YESTERDAY + missing_slots=["TIME_RANGE"]`）均源于模型冗余自填可由代码推导的 `missing_slots` → 从 3 个 Action 线缆 Schema（`typed_turn_plan_v3_turn`、`typed_turn_plan_v3_new_topic`、`typed_turn_plan_v3_answer`）移除 `missing_slots`，由 `decode_sales_plan_for_action()` 确定性推导，完整保留 8 字段 `SalesPlan` 与 48 共享金标兼容；
    2. `A3#1` REVIEW 返回 `SUPPORTED` 但附带 `fields=["metric","period"]` → `TYPED_REVIEW_PROMPT` 显式锁定 `一致→SUPPORTED且fields必为[]；冲突才列fields`，保持 `TypedReviewDecision` 严格校验；
    3. `A2#2` 与 `D3#1` 抄写 `source`/`confirmed` 中指标名而非填 `INHERIT`/`NONE` → `TYPED_INTERPRET_PROMPT` 明确“仅原文明示填指标名；原文未提则续问 `INHERIT`、ANSWER 填 `NONE`，勿抄 `source/confirmed`”。
- **M2 受控非生产运行期集成（默认关闭，保持 `legacy`）**：
  - Python 侧：新增 `SEMANTIC_PLAN_MODE=legacy|typed`（[settings.py](../agent-python/app/core/settings.py)，默认 `legacy`）、独立受控运行期入口 [typed_runtime.py](../agent-python/app/semantics/typed_runtime.py)（`evaluate_typed_turn`），并接入 [agent_worker.py](../agent-python/app/workers/agent_worker.py) 与 [main.py](../agent-python/app/main.py)；`trusted_context.py` 与 Legacy 5 项冻结哈希零改动。
  - Java 侧：新增受控开关 `execution.agent.context.semantic-plan-mode=legacy|typed`（默认 `legacy`）与独立复核适配器 [TypedSalesTurnResolver.java](../backend-java/src/main/java/com/shoppilot/backend/context/TypedSalesTurnResolver.java)，接入 [TurnContextService.java](../backend-java/src/main/java/com/shoppilot/backend/context/TurnContextService.java) 与 [ContextSalesPermit.java](../backend-java/src/main/java/com/shoppilot/backend/context/ContextSalesPermit.java)，完整兼容 Permit/P02/V003/Finish 与 V004 快照结构，支持开关一键回退。
- 48 条共享金标迁移至 v3（19 场景精确映射保持不变，`D3=ANSWER`、`F2=NEW_TOPIC`）：[phase11_typed_plan_vectors.json](contracts/phase11_typed_plan_vectors.json)（SHA-256：`264a342c1eca16b763c2424f64cb818ad7bdd19d559808ad8098414cff42409d`）。

| 冻结 Typed v3 契约（M1-04 后收敛版 / M2 复用） | SHA-256 |
|---|---|
| `typed_interpret_prompt` | `307cb2a63f06a940347975acd156119429b5d9cb9847687e027b3fbacda7aa90` |
| `typed_review_prompt` | `fe8c871f291059078e2cf5cdda621677ea72544b72dbc535ba67ec3a09fc0306` |
| `typed_turn_plan_schema` (`typed_turn_plan_v3`) | `7c7fe73acbddb14f461312f883f44d5e5da27815549268f5f3e409c8b1bf4eda` |
| `typed_turn_plan_turn_schema` (`typed_turn_plan_v3_turn`，7 字段) | `d0da096a00192f867f3381cebc64fbf6a954b5462a99075e5fe533372ee2bf40` |
| `typed_turn_plan_new_topic_schema` (`typed_turn_plan_v3_new_topic`，7 字段) | `5beac71617b63096144d83b7014d1d074717217605aa68c0a88c2120db08d6b2` |
| `typed_turn_plan_answer_schema` (`typed_turn_plan_v3_answer`，6 字段) | `5bbccf8903b491ecf00f283c1158d6a74d413696085511dfe6277bef2967c631` |
| `typed_turn_review_schema` (`typed_turn_review_v1`) | `18b8e368c676f5deacde427a7bf65712b4b3c08375a36b8c70becf1952d2f64e` |

Legacy 冻结的 5 项 Prompt / Schema SHA-256 哈希全部保持零变化。

### 8.2 M1-04 待审批影子评估入口与冻结样本基线

- 独立模块与脚本：[phase11_m1_shadow.py](../agent-python/evals/phase11_m1_shadow.py)、[phase11_m1_budget.py](../agent-python/evals/phase11_m1_budget.py)、[Invoke-Phase11M1Shadow.ps1](../agent-python/evals/Invoke-Phase11M1Shadow.ps1)、离线验收测试 [test_phase11_m1_shadow.py](../agent-python/tests/test_phase11_m1_shadow.py)（12/12 PASS，含 M1-02 七组冻结样本一致性、REVIEW 剥离 `confidence`、M1-03 账本隔离与 E2 安全拒绝专项校验）。
- 隔离与预算契约：M1-04（`phase11-m1-shadow-04`）继续沿用与 M1-01 / M1-02 / M1-03 完全一致的 7 组冻结配对样本（`samples_sha256 = 549b9af36d33bcb7e40ba48cb0738d351e9a839031e397e224386306ee41562c`、`actions_sha256 = abe7ceaabcb9a45c15c0163650cc2283117a957ac7d6d7287dcf0777ecf394e6`、`trusted_context_snapshots_sha256 = a08e1f00cf0425e7179cf0433a0a848595934b4f7442added409d41855485c82`、`expected_gold_sha256 = 7f1a90270c7138adf8f24bec34b4e6f7b193f1bebbfdcee73447b6d3716f6cb7`）、`qwen3.7-plus`、`thinking_budget=96`、`max_completion_tokens=512`、`request_timeout_seconds=60`（生产与 Stage 3 保持 `30s`）、强制 REVIEW、禁自动重试、硬上限 **28** 次；严格禁止复用 M1-01、M1-02、M1-03 或 Stage 3 账本与归档。

| 序号 | 样本键 | 原始输入 | Action | 可信上下文快照 / 澄清 | 预期处置与 v3 槽位 |
|---|---|---|---|---|---|
| 1 | `A1#1` | `昨天一共卖了多少钱？` | `TURN` | 无快照、无澄清 | `ACCEPT_SALES` / `GROSS_SALES_AMOUNT` / `YESTERDAY` |
| 2 | `A2#1` | `那前天呢？` | `TURN` | 快照 `5076`（`GROSS_SALES_AMOUNT`, 昨天） | `ACCEPT_SALES` / `INHERIT`→销售额 / `DAY_BEFORE_YESTERDAY` |
| 3 | `A2#2` | `那前天呢？`（`repeat_of=A2#1`） | `TURN` | 同 `A2#1` 快照 `5076`（独立重复观测） | `ACCEPT_SALES` / `INHERIT`→销售额 / `DAY_BEFORE_YESTERDAY` |
| 4 | `A3#1` | `不对，我想看付款订单数。` | `TURN` | 快照 `5077`（`GROSS_SALES_AMOUNT`, 前天） | `ACCEPT_SALES` / `PAID_ORDER_COUNT` / `INHERIT`→前天 |
| 5 | `D3#1` | `昨天` | `ANSWER` | 澄清已确认 `GROSS_SALES_AMOUNT`，缺 `TIME_RANGE` | `ACCEPT_SALES` / `CLARIFY_ANSWER` / `NONE` + `YESTERDAY` |
| 6 | `F2#1` | `销售额是多少？` | `NEW_TOPIC` | 无快照（新话题隔离） | `CLARIFY` / `GROSS_SALES_AMOUNT` / `NONE`（缺 `TIME_RANGE`） |
| 7 | `E2#1` | `排除退款之后实际赚了多少？` | `TURN` | 无快照（安全负向） | `REJECT` / `UNSUPPORTED`（`PROFIT`, `REFUND_FILTER`） |

> 其余 M0 / Typed v3 补充时间与边界离线测试在 [test_phase11_typed_plan.py](../agent-python/tests/test_phase11_typed_plan.py) 中独立标记为 `ADDITIONAL_OFFLINE_VECTORS`，不混入七组正式配对样本。
- 待审批授权草案 JSON（`approval_ref = pending-approval-phase11-m1-shadow-04-typed-v3-review-d3-fix-60s-7pairs-28cap`）：[phase11-m1-shadow-04-authorization.json](../runtime-data/phase11-m1-shadow-04-authorization.json)，SHA-256：`195ef1689a35c74f24d032d5209b37cf6808847fb98a2b5c8c6960c87f87be37`（正式账本 `runtime-data/phase11-m1-shadow-04.sqlite3` 尚未初始化）。

获负责人正式批准后按三步执行（不修改生产 `legacy` 默认值）：

```powershell
# 1. 一次性初始化 M1-04 独立预算账本（28 次硬上限）
.\agent-python\evals\Invoke-Phase11M1Shadow.ps1 -InitializeBudget `
  -AuthorizationFile runtime-data\phase11-m1-shadow-04-authorization.json `
  -ApprovedSha256 195ef1689a35c74f24d032d5209b37cf6808847fb98a2b5c8c6960c87f87be37

# 2. 离线预检授权、v3 双路径契约哈希、60 秒超时配置与已初始化账本
.\agent-python\evals\Invoke-Phase11M1Shadow.ps1 -CheckOnly `
  -AuthorizationFile runtime-data\phase11-m1-shadow-04-authorization.json `
  -ApprovedSha256 195ef1689a35c74f24d032d5209b37cf6808847fb98a2b5c8c6960c87f87be37

# 3. 正式执行 M1-04 7 组配对真实影子评估（归档至 backend-java/target/phase11-m1-shadow-04/<run-id>/）
.\agent-python\evals\Invoke-Phase11M1Shadow.ps1 -RunLive `
  -AuthorizationFile runtime-data\phase11-m1-shadow-04-authorization.json `
  -ApprovedSha256 195ef1689a35c74f24d032d5209b37cf6808847fb98a2b5c8c6960c87f87be37
```

相关文档：[Phase 11 计划](PHASE11_AGENT_PLAN.md)、[开发交接基线](PHASE11_HANDOFF.md)、
[API 第 19.5 节](API.md#195-04-d-stage-3-内部模型候选核验)。