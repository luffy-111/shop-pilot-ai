# Phase 11 Batch 04-B 多轮上下文与主动澄清协议

状态为 **04-B-R1 设计评审稿，待最终批准**。标注「源码已证实」的段落记录当前实现。其余数据结构、接口名称、状态及默认参数均为设计建议，待负责人批准。04-C 须在负责人签核决策表及批准实施边界后启动。

V004 测试库和业务库迁移均已关闭，应用兼容性人工冒烟通过。该结果满足 04-C 的数据库基线条件。关闭证据见 [Batch 02-C](V004_BATCH02_C_BUSINESS.md#最终验收与关闭)，实施入口见 [Phase 11 计划](PHASE11_AGENT_PLAN.md#下一个实施批次)。

## 1. 现状和架构

开工 `main` 为 `41f42776880505030d59b09a1628a637f0d2cfd9`，本地 `origin/main` 为 `2b5e488f6d4175ebb4d01cb1370f31e186e8604b`，领先 2、落后 0，工作区及暂存区干净。当前源码与 04-A 的相关发现一致。

R1 开工时上述 Git 引用未变，暂存区为空。保留并就地修订前轮已修改的本计划及未跟踪的本设计稿。初稿的「P01 首次调用持久化语义时间锚」在本修订中被 Start 不可变锚点替代。

| 事实 | 源码依据 |
|---|---|
| Java 读取同商家、用户、会话内已成功的完整 USER/ASSISTANT 对。先按序号选最近 10 轮，再以整轮装配为正序，单条 32 KiB、合计 128 KiB。现有历史 SQL 未限定旧执行来源 | [历史 SQL](../backend-java/src/main/java/com/shoppilot/backend/mapper/ChatMessageMapper.java#L48) · [装配工厂](../backend-java/src/main/java/com/shoppilot/backend/service/AgentStreamRequestFactory.java#L24) |
| J01 的历史仅有 `role` 和 `content`。Python 解析后只比较本轮身份、问题和期限，随后丢弃 J01 assertions。P01、Worker、INTERPRET 与 REVIEW 当前均没有历史语义投影 | [J01 DTO](../backend-java/src/main/java/com/shoppilot/backend/dto/AgentStreamRequest.java#L12) · [P01 Java](../backend-java/src/main/java/com/shoppilot/backend/service/AgentContextService.java#L28) · [编排器](../agent-python/app/execution/execution_orchestrator.py#L246) · [双阶段输入](../agent-python/app/semantics/interpreter.py#L113) |
| `resolved_context` 属于执行，库列可写，但 J01 及正常 Finish 实际传 null。Real 读端校验 null。CLARIFICATION 目前收敛为语义拒绝及 PARAM_INVALID | [V001](../database/migrations/V001__initial_schema.sql#L167) · [Real Reader](../backend-java/src/main/java/com/shoppilot/backend/agent/sse/RealExecutionResultReader.java#L29) · [权威 Finish 适配](../backend-java/src/main/java/com/shoppilot/backend/service/AgentResultEvidenceVerifier.java#L182) · [语义拒绝](../agent-python/app/workers/agent_worker.py#L287) · [错误映射](../agent-python/app/execution/execution_orchestrator.py#L36) |
| V15 严格白名单仅有 `conversation_id`、`client_request_id`、`content`。Start 先提交 USER 再签发 Grant。MySQL Finish 带会话和执行锁，提交不确定时独立核实，Real 成功正文和来源在确认提交后发送 | [入口](../backend-java/src/main/java/com/shoppilot/backend/controller/ChatStreamController.java#L194) · [Start](../backend-java/src/main/java/com/shoppilot/backend/service/AgentExecutionService.java#L86) · [Finish](../backend-java/src/main/java/com/shoppilot/backend/service/AgentExecutionService.java#L168) · [提交核实](../backend-java/src/main/java/com/shoppilot/backend/service/FinishCommitVerifier.java#L47) · [SSE Writer](../backend-java/src/main/java/com/shoppilot/backend/controller/ChatSseWriter.java#L65) |

设计保留 B + C。**会话澄清记录**保存等待及消费的生命周期。**执行上下文快照**保存一次已提交查询所采用的条件和来源。Java 确定话题边界、持久化时间锚并管理派发授权。Python 使用 P01 投影独立解释和复核。Redis 管理登录态和本轮 Grant，Python Registry 管理在途任务及连接。

```mermaid
flowchart LR
    U["V2 请求"] --> S["Java Start<br/>提交 USER、时间锚和认领"]
    S --> P["J01 / P01<br/>只读匹配本轮、投影安全前序"]
    P --> M["Python INTERPRET / REVIEW<br/>独立判断关系、字段和时间"]
    M --> G["Java 出站许可<br/>允许时先提交起送标记"]
    G --> T["P02 / 知识工具"]
    T --> F["Java Finish<br/>复核与原子持久化"]
    M --> F
    F --> C["提交确认或独立核实"]
    C --> R["公开 SSE / MySQL 读回"]
```

## 2. 执行快照与历史继承

### 2.1 存储选择与快照字段

| 选项 | 事务和审计 | 代价 |
|---|---|---|
| 扩展 `agent_execution.resolved_context` | 复用执行原子写和既有 JSON 比较，须额外校验版本、来源和只写一次。按来源、版本检索及追踪跨执行引用需额外索引或 JSON 扫描 | DDL 较少。现行请求及结果字段必须按 Profile 隔离，旧读写路径对它要求 null |
| 独立 `execution_context_snapshot` | 用执行 ID 做主键，一次 INSERT 随成功 Finish 原子提交，来源和查询索引可显式声明。提交核实新增快照完整性证明 | 需要新表及一次关联读，版本不兼容可过滤，旧 JSON 字段保持原契约 |

**推荐独立快照表。** 主键 `execution_id`。记录 `merchant_id`、`user_id`、`conversation_id`、`topic_root_execution_id`、`source_user_message_id`、`source_assistant_message_id`、`source_user_seq`、`inherited_from_execution_id`（可空）、`clarification_id`（可空）、`context_schema_version`、`semantic_contract_version`、`policy_version`、`approved_context`、`evidence_digest` 和 `created_at`。引用源用户和助手的正文摘要也纳入证据摘要，摘要存储和编码须采用本节及第 7 节约定。

- 归属外键使用现有会话三元组与执行的 `(merchant_id, conversation_id, id)`。继承引用应限定同归属，可使用快照表的复合唯一键作外键。消息引用使用主键外键，Java 在锁内同时核对商家、会话、执行、角色、状态、序号及正文摘要。若要数据库强制消息复合归属，新增复合唯一索引须单独评估。
- 查询索引建议 `(merchant_id,user_id,conversation_id,topic_root_execution_id,source_user_seq DESC)`。快照只允许成功核验后插入一次，带已知 Schema 版本、显式来源、UTC 毫秒及策略。状态读取和历史读取不能用未提交记录。正常业务写路径不更新或覆盖快照。
- `approved_context` 严格对象。首版 `intent=BUSINESS_ANALYTICS`，`metrics` 去重且仅接受 `GROSS_SALES_AMOUNT`、`PAID_ORDER_COUNT`，`basis=PAID_AT_GROSS`，`interval` 含 `start_time`、`end_time`、`time_zone=Asia/Shanghai`，`constraints` 为已验证条件集合，首版 P02 暂只接受空集合。不得继承 P02 不能表达的筛选条件。JSON 形态、字段与 UTC 数值由 Java 严格验证。
- Java 比较当前接地决定、来源快照/澄清版本、**本轮** P02 参数及 V003 成功事实后自行构造快照。旧 Grant、旧回执、旧金额、未经核验的模型文本与 Qdrant 引用不得写入可继承投影。首版知识问答继续走现有证据约束。

### 2.2 资格、失效和投影

1. 来源须在本轮 USER 之前，同商家、用户、会话和话题，来源 `CHAT_API` 且已提交 `SUCCEEDED`，USER 与 ASSISTANT 都完整。按当前 Grant 和当前业务政策重验可读性、能力及时间范围。已删除、修订、撤权、旧版本、空快照、摘要不符一律不可继承。物理删除的外键策略须随迁移批准。含已失效来源的快照只保留审计用途。
2. **展示窗口**继续服务 V14 或旧 J01 文本兼容。**业务继承窗口**由 P01 返回有界结构化投影，无 ASSISTANT 自然语言正文。只有第 2.4 节判定出的**首个合格前序**可作为继承来源。其余最多 3 项用于关系判断的候选元数据必须标记为不可继承，可直接省略。到达任何阻断边界即停止。
3. 建议投影至多 **8 KiB UTF-8**（快照列表和澄清投影合计）。作为模型输入的历史数据预算建议 **1024 Token**，与 Provider 本轮剩余输入额度取小。使用供应商计数或已验证的保守计数。无法证明预算时省略历史，若必要字段因此不足则澄清。按整个对象裁减，禁止拆字段或截断证据。INTERPRET 和 REVIEW 使用相同投影、当前原文和段 ID，但各自产出判断，不读对方结果。
4. Start 持久化本轮 USER 序号、前序位置及继承候选引用。显式 `NEW_TOPIC` 在 Start 建立新话题根。普通 `TURN` 的最终话题关系由 Java Finish 复核并写入。受信回答关联走独立的澄清状态，不能借普通快照越过其缺项。

### 2.3 合并规则与示例

优先级为 **当前明确字段及否定 → 已绑定的有效澄清目标 → 同话题最近有效快照 → 无来源时澄清**。用户须通过语义上明确的延续表达或显式回答动作提出继承。既无新条件也无延续证据的普通问句独立理解。只允许继承被证明仍适用的字段。明确排除旧条件时将其清除。用户提出不支持的限制、多目标、矛盾指标或时间时，按合法澄清或既有失败收敛，未批准前零派发。

以下示例统一以 Java Start 固定的 `turn_time_anchor=2026-12-02T06:00:00.000Z`、`Asia/Shanghai` 为例。旧快照为最近七天销售额，已确认 UTC `[2026-11-24T16:00:00.000Z, 2026-12-01T16:00:00.000Z)`。

| 本轮输入 | 合并决定 | UTC 结果或失败 |
|---|---|---|
| 那昨天呢 | 继承销售额并整组替换时间 | `[2026-11-30T16:00:00.000Z, 2026-12-01T16:00:00.000Z)` |
| 那上个月的呢 | 继承销售额并整组替换时间 | `[2026-10-31T16:00:00.000Z, 2026-11-30T16:00:00.000Z)` |
| 不对，只查支付订单数 | 以支付订单数替换旧指标，保持既有绝对区间 | `[2026-11-24T16:00:00.000Z, 2026-12-01T16:00:00.000Z)` |
| 那订单数量呢 | 指标语义不明，不能替换为已支付订单数 | 澄清指标，零 P02 |
| 最近七天 | 有明确同话题指标时，新相对表达用本轮锚点重算。无明确指标时澄清 | 本例同旧区间，请求晚一天时仅本轮明确的相对表达移动窗口 |
| 按刚才的口径再查一次 | 明确请求完整继承时，用同一快照的指标、口径及绝对区间，重新授权和查询 | 同旧区间，使用新执行及新回执 |
| 不查上周，查昨天 | 有明确历史指标时，清除旧范围后完整替换 | 昨天的 UTC 半开区间 |
| 不查上周 | 否定旧范围但无替代范围 | 澄清日期，零 P02 |
| 昨天还是上周的销售额 | 范围冲突 | 澄清选择，零 P02 |
| 最近七天仅工作日 | 筛选当前工具无法表达 | 既有不支持路径，零 P02 |
| 上轮查询口径失效后只说“那昨天呢” | 不复活旧口径，不扫描更早轮填补 | 澄清所需指标或口径，零 P02 |
| 另问退货规则 | 新话题，单独核对知识权限和来源 | 沿用知识查询，零 P02 |

口径只由已授权能力和当前策略决定。支付订单数与销售额共用 `get_sales_summary`，若用户仅选支付订单数，建议 Java 从同一权威结果展示相应字段，展示变更纳入协议和验收审批。

### 2.4 Topic Continuity & Boundary Protocol

**源码已证实。** `Conversation` 保存归属及下一消息序号，`AgentExecution` 保存轮次状态、期限及预留上下文，没有话题头或关系状态。请求工厂的历史 SQL 先筛选成功整轮，失败和无助手消息的轮次不可见，不能拿这份列表判定是否越过了中间轮次。编排器校验后丢弃 J01 历史，INTERPRET 和 REVIEW 当前均只读本轮原文。Worker 只根据批准的单轮意图选工具。 [会话和执行字段](../database/migrations/V001__initial_schema.sql#L152) · [请求工厂](../backend-java/src/main/java/com/shoppilot/backend/service/AgentStreamRequestFactory.java#L37) · [Start](../backend-java/src/main/java/com/shoppilot/backend/service/AgentExecutionService.java#L86) · [解释与审核入口](../agent-python/app/semantics/interpreter.py#L113) · [Worker 路由](../agent-python/app/workers/agent_worker.py#L287)

**设计建议，待批准。** 公开 `TURN` 是提交自然语言的动作，`NEW_TOPIC` 是显式换题动作。`CONTINUE`、`INDEPENDENT`、`AMBIGUOUS` 是两阶段候选的关系枚举，不是公开动作，也不是数据库继承权。

| 关系候选 | 双阶段各自给出的原文依据 | Java 可批准的效果 |
|---|---|---|
| CONTINUE | 明确省略或续接同一经营目标，如用「那昨天呢」替换日期；引用同一个当前唯一可继承来源，核对当前条件及否定 | 复核前序、话题和版本后，才可沿用受支持字段 |
| INDEPENDENT | 当前原文形成独立目标，或客户端显式换题。完整的经营问题、知识问答和纯寒暄可独立处理 | 独立经营成功且快照有效时建立新话题根。知识问答建立边界。经证实的纯寒暄可透明 |
| AMBIGUOUS | 仍不明确的指代、同一表达可解释为多种目标、阶段关系或引用分歧 | 无继承、零工具；有合法单一待补目标才进入澄清，其余按失败收敛 |

INTERPRET 和 REVIEW 接收同一份 P01 投影，但互不读取输出。各自返回关系、原文证据定位、引用候选 ID、显式替换或否定。关系及所选来源必须一致。Python 不指定可信话题根、边界或继承资格。Java 在 Finish 重新读取本轮 USER、前序位置、澄清记录和候选快照，复核同归属、边界、版本、原文证据与实际业务事实，持久化 `accepted_relation`、`history_effect`、`topic_root_execution_id`、`source_execution_id`、来源摘要及原因。显式 ANSWER、ABANDON 的结果保留独立的状态机证据。

| 权威终态及历史效果 | 对下一轮经营继承的处理 |
|---|---|
| 经核验的成功经营及有效快照 `BUSINESS_HEAD` | 成为唯一可继承前序，已失权、修订或策略失效则转为阻断 |
| 成功知识问答，包括固定无证据回复 `BARRIER` | 阻断旧经营范围。下一轮完整销售问题作为独立新目标。只说「那昨天呢」不能回查知识问答之前的销售快照 |
| 成功且 Java 复核为纯寒暄 `TRANSPARENT_GREETING` | 可以越过该轮保留之前的经营窗口。夹带业务、失败寒暄及未证实的旧记录均不透明 |
| FAILED、INTERRUPTED、PARTIAL、未提交、缺可信结果或一般成功但无快照 `BARRIER` | 阻断普通 TURN 的继承。无效回答后的显式 ANSWER 仍可按新的 OPEN 引用继续，它不通过普通历史继承 |
| NEW_TOPIC、澄清结果、显式放弃、旧 Profile 无分类 | 默认阻断。独立新主题成功经营可以建立自己的快照。后继澄清只沿其已绑定的原始目标继续 |

从本轮 USER 序号之前按**实际执行链**倒序检查，先检查每一轮的权威历史效果，再决定是否加载快照。首个非透明轮次、失效记录或缺口即止。序号间隙若能由已知完整记录解释，可按其真实效果处理。缺失、被删除或无法核实的轮次按阻断。查询不得先过滤成成功快照再排序。达到投影预算或查验上限仍无法证明连续关系时，返回无继承来源。

| 前序及当前原文 | 判定与预期 |
|---|---|
| 销售额 → 纯「你好」成功 →「那昨天呢」 | CONTINUE，唯一候选为原销售快照，重算昨天 |
| 销售额 → 退货规则成功或无证据 →「那昨天呢」 | AMBIGUOUS，零 P02，旧快照不可见 |
| 销售额 → 退货规则 →「昨天销售额是多少」 | INDEPENDENT，参数仅从本轮确定，成功后开新经营根 |
| 销售额 → FAILED / 无快照成功 / 旧 Profile →「那昨天呢」 | 阻断，零 P02，即使前一销售快照仍有效 |
| 销售额 →「查昨天销售额，另说退货规则」 | 多目标，按既有拒绝，不继承或派发 |
| 满足字面日期但阶段分歧、引用其他话题 ID | AMBIGUOUS 或协议拒绝，不能取任一阶段的可执行部分 |

## 3. 会话澄清数据模型

建议关系表 `session_clarification` 与追加写审计表 `clarification_transition`。下列字段为设计名称，未创建迁移。

| 字段 | 约束及用途 |
|---|---|
| `clarification_id` | 服务端生成不可预测 UUID，主键。它只关联记录，访问权由登录及三重归属决定 |
| `merchant_id,user_id,conversation_id` | 正整数、非空，复合外键引用同归属会话 |
| `origin_execution_id,origin_user_message_id` | 原始业务目标的执行及 USER 消息。连续澄清沿用原根 ID |
| `asked_by_execution_id,clarification_message_id` | 本次提问的执行和同轮 ASSISTANT，ASSISTANT 唯一关联一条澄清记录 |
| `parent_clarification_id,step_no` | 首问父项为空，后继引用上一条。原目标与步号唯一，同一父记录至多一个后继。两步限制待批 |
| `missing_slots,confirmed_context` | JSON 数组与对象。首版缺项限 `METRIC`、`TIME_RANGE`，可附稳定原因如 `AMBIGUOUS_METRIC`。字段严格白名单、唯一、有界。已确认字段携带来源引用与摘要，不能同时标记为缺项，不含用户自由指令、凭据、旧结果 |
| `status,version` | 初始 `OPEN/1`，每次状态迁移仅加 1。已有状态和版本同时参与条件更新。终态不可改回开放 |
| `created_at,updated_at,expires_at,closed_at` | UTC `DATETIME(3)`。到期时间表示等待回答的窗口，连续澄清不自行延长原目标等待窗口 |
| `claimed_by_execution_id,claimed_at` | 当前回答执行在 `CLAIMED` 时必填。历史认领由转换审计保留 |
| `consumed_by_execution_id,consumed_at,close_reason` | 仅 `CONSUMED` 要求消费执行与时间，并与对应认领一致。其他终态记录关闭时间和固定原因码 |

执行引用外键复用执行的同商家、会话复合键。USER/ASSISTANT 用主键外键，Java 在会话锁内验证执行归属和消息角色。建议以生成列在 `OPEN` 或 `CLAIMED` 时复制 `conversation_id`，其余为 NULL，建唯一键保证每会话最多一条活动记录。索引建议包括会话归属及状态、`(status,expires_at,clarification_id)`、认领执行和消费执行。消费执行 ID 的非空值唯一。

审计表主键为 `(clarification_id,to_version)`，追加保存 from/to 状态及版本、归属、触发动作、相关执行和消息 ID、幂等摘要、时间及固定原因。对外产生的创建、认领、消费或关闭均留下同事务证据。状态行和审计行禁止有脱敏需求之外的自由正文。清理先确认保留期限、会话删除政策和外键策略，不能让清理破坏提交核实或令旧引用重新有效。

为新协议增加每执行持久的绑定元数据，建议独立一对一记录 `execution_turn_binding`，复用现有执行唯一键。Start 原子创建 `protocol_version`、`action`、`history_cursor`、本轮 USER 消息 ID、显式澄清 ID/提交版本、认领后版本、公开请求指纹及不可变 `turn_time_anchor`。其中 `history_cursor` 固定 USER 序号边界、最近实际前序及唯一可继承来源的引用或空值。显式 NEW_TOPIC 当场写入话题边界。正常 TURN 和 ANSWER 的最终 `accepted_relation`、`history_effect`、`topic_root_execution_id`、来源及 `result_kind` 由 Java Finish 一次写定。绑定缺失或未核实的已结束轮次对普通继承按阻断处理。

绑定另保存 Java 管理的出站门禁状态与相应证据摘要，具体见第 4.2 节。P01 在本轮已提交的绑定上只读核验与投影，不承担语义锚定、认领或工具授权写入。

## 4. 状态机与关联

```mermaid
stateDiagram-v2
    [*] --> OPEN: 提问事务提交
    OPEN --> CLAIMED: 回答 Start 提交
    OPEN --> CANCELLED: 用户放弃
    OPEN --> SUPERSEDED: 新话题
    OPEN --> EXPIRED: 等待期限到达
    CLAIMED --> OPEN: 无效回答且权威证据证明零派发
    CLAIMED --> CONSUMED: 成功查询或接受部分回答并新建后继
    CLAIMED --> CLAIMED: 权威状态未核实，禁止再次认领
    CLAIMED --> CANCELLED: 已证实或无法排除派发的失败终态
    CLAIMED --> EXPIRED: 未完成且等待期限已过
    CONSUMED --> [*]
    CANCELLED --> [*]
    SUPERSEDED --> [*]
    EXPIRED --> [*]
```

| 转换与主体 | 前置条件与事务 | 失败、恢复和重试 |
|---|---|---|
| 无 → OPEN，Java Finish | 双阶段澄清候选均已核验，合法可补字段仍缺，零业务派发。ASSISTANT、执行澄清终态、澄清记录和审计同提交 | 回滚均不可见。未知提交独立核实。重复 Finish 只返回已有结果 |
| OPEN → CLAIMED，Java Start | 会话所有者提交 ANSWER，ID、版本、话题、缺项绑定及到期均有效。与新执行、USER、执行绑定和审计同提交 | 回滚不认领。确认提交后才签发新 Grant。同幂等键不重签发。另一回答不得排队消费旧版本 |
| CLAIMED → OPEN，Java Finish 或补偿 | 无效回答已获双阶段结论、有界等待未过期，并满足第 4.2 节的 Java 零派发证明。另允许已确认从未签发 Grant 或开启出站许可的安全补偿。版本递增，保留原澄清消息 | 正常无效回答写模板及独立澄清结果，提交后返回同 ID 新版本。补偿只经状态读回，不制造成功。无法证明零派发时保持认领待核实或安全关闭 |
| CLAIMED → CONSUMED，Java Finish | 同一认领版本及当前用户、原问题绑定，回答经独立复核。成功业务结果时与快照和 ASSISTANT 同提交。仍缺项但已补齐至少一项时可在同事务建立后继 OPEN | 原状态永远终结。后继须保留原目标、原等待截止和递增步号。次数或时间耗尽时按已定义失败关闭，不再提问 |
| OPEN → CANCELLED，Java | 只有显式 ABANDON、同归属与版本匹配，可与本轮关闭确认消息和终态同提交 | 同键返回原结果。竞争中若已被认领，用确定的冲突结果告知客户端 |
| OPEN → SUPERSEDED，Java Start | 明确 NEW_TOPIC，在创建新的执行、USER 和话题根的同一事务关闭旧记录。旧记录 ID 永久不可消费 | 若新问题后续模型失败，已提交的换题仍有效。旧请求重放不能恢复被替代记录 |
| OPEN → EXPIRED，Java | UTC 时钟达到等待截止。读取即不给有效引用，可按会话锁执行有界状态收敛 | 不依赖常驻计时器或 Redis TTL。重复核实幂等 |
| CLAIMED → CANCELLED / EXPIRED，Java Finish 或恢复 | 当前执行可证明已终结，但结果不具备合法消费条件时安全关闭。存在或无法排除派发时用 CANCELLED 和固定原因。可证明零派发且等待窗口已过时可置 EXPIRED | 无法确认执行终态时保持 CLAIMED 待核实，无可用引用。重启核对权威执行、期限及认领版本，不后台重跑。等待到期不会抢占仍合法运行的认领 |

### 4.1 显式关联与 CLAIMED 的选择

| 决策 | 对照与推荐 |
|---|---|
| 显式关联 vs 隐式关联 | **选择显式**。客户端回答“销售额”时发送当前澄清 UUID 和版本。服务端校验整个会话归属、原问题及版本，不能被伪造 ID 或粘贴旧消息绕过。隐式从唯一 OPEN 和模型意图猜测用户在回答还是换题，容易误消费且不好在重发时核对。旧客户端保持原请求格式 |
| CLAIMED vs 直接消费 | **保留 CLAIMED**。模型验证在事务外，Start 先锁定一次合法认领，Finish 可判定答案无效、补部分或完成业务。Start 直接消费会在答案验证前关闭问题。只在 Finish 直接消费则需另外持久化认领、限制前置派发，恢复语义仍然存在。增加状态的成本由审计和明确恢复规则控制 |

建议新版本支持 `TURN`、`NEW_TOPIC`、`ANSWER`、`ABANDON`。TURN 允许在无活动澄清时提出同话题续问。OPEN 存在时，TURN 返回显式选择继续回答、放弃或换题，模型不得猜测。ANSWER 与 ABANDON 必须带引用及版本。NEW_TOPIC 不携带旧澄清关联，由 Java 在会话锁下关闭当前 OPEN。两个并发请求中先持锁且提交者生效。若记录已 CLAIMED 且本轮尚未终结，换题和放弃均走受控冲突，不能抢占原执行。当前活动执行的取消仍走现有资源规则。

幂等作用域沿用商家、用户、会话、`client_request_id`。指纹包括协议版本、精确 USER UTF-8 字节、会话、幂等键、动作、澄清 ID 及客户端看到的版本，空值按规范编码。相同键而任一输入不同时拒绝。完全相同的已提交请求先返回原执行定位，再由状态读回观察终态。原 V15 的幂等规则保持。

### 4.2 Invalid and Partial Clarification Recovery

**源码已证实。** P02 在 Analytics 查询前先确认 V003 认领并复核当前 Grant。知识链路在 Java P05 核验之前可先执行查询 Embedding 及召回，之后还可能有重排和再次 P05。当前 P05 没有与 V003 等效的零出站凭证，缺少 Python 工具引用、P05 记录、来源或 P02 回执都不足以证明所有业务出站为零。 [P02 和认领](../backend-java/src/main/java/com/shoppilot/backend/service/SalesSummaryToolService.java#L63) · [知识路由](../agent-python/app/workers/agent_worker.py#L218) · [检索顺序](../agent-python/app/knowledge/retrieval.py#L176) · [P05 控制器](../backend-java/src/main/java/com/shoppilot/backend/controller/InternalKnowledgeEvidenceController.java#L45)

**设计建议，待批准。** 新 Profile 用 Java 持久化的起送许可作为权威上界。绑定从 `NOT_AUTHORIZED` 起步。任何注册的业务出站第一步前，须由 Java 持会话与执行锁核验当轮身份、能力、认领版本、期限及原文绑定，并确认提交一次 `MAY_HAVE_DISPATCHED` 标记。标记绑定批准的能力和参数摘要，不回退。Python 只有收到确定提交的许可才可发出请求。P02/P05 服务端同时复核相应许可。知识路径的许可必须早于查询 Embedding 和 Qdrant，而不是只放在 P05。复核也覆盖外部重排及后续 P05。未能纳入门禁的业务路径不能用于认领恢复。语义 Provider 调用和其物理关闭独立管理。

零派发只在 **Java 已封闭该认领的后续派发、确定终态或同一原子事务完成终结、当前 Profile 能证明所有实际业务工具受门禁覆盖、权威标记始终为 NOT_AUTHORIZED、无相反的回执或审计证据** 时成立。许可提交未知时禁止发送，核实不充分仍按可能派发。P02 的 PENDING/UNKNOWN、任何知识出站已获许可、Provider 超时导致证据无法闭合、执行或清理状态待核实时，禁止 CLAIMED → OPEN。已确认终态且无法安全恢复时关闭为 CANCELLED。终态或提交结果仍不确定时保留 CLAIMED 待核实，无可回答引用，无自动重做。

| 样例 | 同一 Finish 事务的要求 | 提交后交付 |
|---|---|---|
| 「利润」不受工具支持，确认零派发且未过期 | 本轮回答结束为 `CLARIFY_REQUIRED / CLARIFICATION_RETRY`。原记录 CLAIMED → OPEN，**同一 ID、版本递增、步骤和到期时间不变**；原提问 ASSISTANT 保留，另存本轮固定提示 ASSISTANT 和关联审计。无成功快照。例为初次 OPEN v1、认领 v2、恢复 OPEN v3 | 发送固定提示 `delta → done`，done 携带同一 ID 的 v3。用户继续回答须用新版本和新幂等键。若等待期已过则不恢复，按过期失败交付 |
| 「销售额」有效，但仍缺日期 | 当前执行结束为 `CLARIFY_REQUIRED / CLARIFICATION`。认领记录变 CONSUMED，原目标 Execution/USER 保持不变；后继行使用新 ID、OPEN v1、`step_no+1`、原截止时刻。旧消费、新提问 ASSISTANT、后继和两份审计同提交。已填指标有本轮 USER 证据。无 P02 和成功快照 | `delta → done`，只返回后继的新引用。旧引用永久不可消费。超出批准步数或等待期限时按已定义失败闭合，不产生后继 |
| Provider 超时且未能证明零派发，或回执 UNKNOWN | 仅在 Java 能核实执行终态时按现有失败类别收敛并安全关闭。否则保持 CLAIMED 待核实。任何分支均不重新开放该记录，无成功快照 | 未确认提交时 `persisted=false`，无正文和引用。已确认失败可读回，不能用 SSE 状态代替 Provider 关闭证据 |

重试提示属于本轮 ASSISTANT。原提问 ID 保持为审计根，活动投影可附最新提示消息 ID，由提交已确认的转移审计得到。新模板不得把「利润」映射成销售额或支付订单数。

## 5. Java Start、Finish 和未知提交

**锁顺序。** 保持同会话所有写操作先锁 `conversation`。若需锁多个执行，按 ID 升序，再按执行 ID 锁轮次绑定与出站许可、该会话的澄清记录（按 ID 排序）、已有消息（按序号）、已有快照（按执行 ID），接着走原有 P02 回执或知识文档的既定锁序。新的记录在持有归属父锁后插入。用于确定锁集合的预读不能代替锁后验证。恢复、过期、换题、放弃、起送许可和独立核实均使用同一顺序。跨会话操作禁止同时持有多会话锁。事务内不等待模型、Python 或 SSE。

1. **Start。** 先鉴权及检查输入，然后在会话锁下先检查幂等和活跃执行，再验证请求关联、版本、时钟。写执行、USER、前序、时间锚及认领证据，推进序号后提交。新话题原子关闭旧 OPEN。显式 ABANDON 采用 Java 本地写事务，持久化 USER、固定 ASSISTANT、关闭状态和执行终态，不签发 Grant。普通新执行确认 Start 提交后再发新 Grant。
2. **待核验的回答。** P01 给出认领后的版本、原始 USER 引用及允许补齐的字段。Python 只按当前 USER 新证据核准字段。涉及未补齐字段、混合意图、权限不足、时间或能力冲突的决定不得派发工具。对已补齐合法答案，首次派发前复核本轮有效执行与绑定，仍走实际 P02、受信参数及授权校验。保留 P02/V003 现有幂等门禁，不从历史取回执。CLAIMED 由同会话写锁和本轮活跃执行保护，运行中不接受独立澄清变更。
3. **Finish。** 通过完整内部流才能进入权威核验。事务内重核身份、request、execution、conversation、期限、本轮 USER ID/序号/原文摘要、来源和策略版本。校对 Start 已提交的时间锚和前序，从同一权威引用复原可用投影，依据本轮证据核对 UTC 两端及 V003 实参。ANSWER 另核对原始执行与 USER、澄清 ID、认领版本及消费人。澄清分支按第 4.2 节核实零派发，再按固定模板与 OPEN、后继或恢复记录同提交。成功查询分支写本轮 ASSISTANT、快照、CONSUMED、话题关系与执行终态，更新序号。已终结执行不追加消息、快照或状态迁移。
4. **提交结果未知。** 在原回调完成后截取不可变的 before/after 证据。在新事务中按同样的锁序核验执行身份和终态、USER/ASSISTANT、消息序号、已写定的话题关系、时间锚、状态审计的旧/新版本、认领及消费者、正式快照内容和摘要。已被合法后续迁移的状态应通过不可变审计证明原提交。会话序号允许合法后续增长，须核对本轮分配的序号及消息。只有证据足以确认回滚时才报告回滚，否则保持 UNKNOWN。
5. **不重放。** START UNKNOWN 先按原幂等键读取绑定与认领证据。当前请求只在确认提交后签发其唯一 Grant，不重新执行写回调或派发工具。若进程退出且无法证明 Grant 是否已签发，按现有执行恢复或超时收敛，不自动续跑。FINISH UNKNOWN 不发公开正文或可消费标识，客户端凭同一执行或会话重读。数据库已提交与 Provider 已物理关闭仍分别证明。

首版 ANSWER 仅准入 `BUSINESS_ANALYTICS` 的指标和时间补齐，候选不得把已认领回答切到知识或其他工具。04-C 建议限制本轮一次批准的 P02 统计调用。首版限制不能替代第 4.2 节的实际出站路径复核。

### 5.1 Immutable Turn Time Anchor

**源码已证实。** Start 在会话锁内读取 Java Clock，将 `now` 保存为 `started_at` 并计算 deadline。当前 P01 的 Java 服务另取当前 Clock，返回 `server_time`。旧 Python Worker 用该值解析业务区间，Registry 也用它计算 execution 与 Grant 的剩余时间。因而直接把 P01 的 `server_time` 改成旧时间会放宽 Python 观察到的剩余期限。当前 Finish 的提交异常核实发生在独立事务，不重放已完成的写回调。 [Start 时钟](../backend-java/src/main/java/com/shoppilot/backend/service/AgentExecutionService.java#L105) · [P01](../backend-java/src/main/java/com/shoppilot/backend/service/AgentContextService.java#L45) · [Registry](../agent-python/app/execution/execution_registry.py#L229) · [时间解析](../agent-python/app/semantics/temporal_resolver.py#L32) · [提交异常处理](../backend-java/src/main/java/com/shoppilot/backend/service/AgentExecutionService.java#L389)

| 备选 | 结论 |
|---|---|
| A · Java Start 接受本轮时固定锚 | **推荐**。取会话锁后接受 `client_request_id` 且决定写入本轮时读取 Java Clock，以 UTC 毫秒写入同一 Start 事务。建议复用与 `started_at` 相同的时刻，并在绑定中注明锚规则版本 |
| B · P01 首次调用锚 | 锚点受排队、网络和重启影响，同一用户表达可能跨日变义。为稳定还需引入 P01 写入及提交未知流程。删除初稿的该建议 |
| C · 其他现有服务端锚 | USER `created_at` 可支持审计，但数据库默认时刻与接受时刻不是同一来源。读取时刻及 Grant 签发时刻也可能在次日。客户端或 Provider 时间无业务权威 |

**设计建议，待批准。** 新版 P01 只读返回已提交的 `turn_time_anchor`，并继续实时生成用于有效性及剩余预算的 `server_time`。在新 Profile 中，当前相对日期只用 `turn_time_anchor`。INTERPRET 与 REVIEW 独立读取相同锚及当前 USER、投影，Resolver 统一计算上海区间再转 UTC。历史已确认的绝对区间不滚动。合法后续回答有自己的 Start 锚，但仍继承原目标已确认的绝对区间。只有回答明确给出新的相对日期时才使用回答轮的锚。

Start UNKNOWN 须核实原执行、USER、绑定及时间锚一起提交。确定前不签发 Grant。P01 读回或响应未知时终止本轮派发、不回退本地时间、不自动重试；只读操作本身不产生 P01 持久化提交未知。任何允许的后续核对仍须读取同一不可变锚，并以最新实时钟检查授权是否失效。Finish 从持久绑定重读锚，核对输入原文、关系及依据、上海日历计算的 UTC 两端和本轮权威回执。旧 Profile 继续用现行 P01 `server_time`，不改其语义或预算。

跨日验收样例为上海 **2026-12-02 23:59** 接受请求，**2026-12-03 00:01** 执行 P01，且本轮仍在有效期内。新 Profile 的「昨天」是上海 12 月 1 日，UTC `[2026-11-30T16:00:00.000Z, 2026-12-01T16:00:00.000Z)`。旧 Profile 沿原契约按 P01 判断为上海 12 月 2 日，UTC `[2026-12-01T16:00:00.000Z, 2026-12-02T16:00:00.000Z)`。另验证到达服务器在零点前但在会话锁下零点后接受时，以后者为准，以及编码截断、月年跨界、闰日、零点空区间、重复 P01 和锚篡改。

## 6. V1/V2 Compatibility & Recovery

**源码已证实。** V15 是 `POST /api/v1/chat/stream` 三字段入口，V14 通过 `GET /api/v1/conversations/{conversation_id}/messages` 读消息，V16 通过 `GET /api/v1/agent-executions/{execution_id}` 读执行。当前公开 done 含状态、耗时、用量、助手消息 ID、`persisted` 及公共信封。建流前统一 JSON 错误信封为 `code,message,data,timestamp,requestId`，追踪 ID 在 `X-Request-ID` 中回传。现无澄清终态、关联字段或按客户端键查询的公开端点。 [V15](../backend-java/src/main/java/com/shoppilot/backend/controller/ChatStreamController.java#L194) · [V14](../backend-java/src/main/java/com/shoppilot/backend/controller/ConversationController.java#L38) · [V16](../backend-java/src/main/java/com/shoppilot/backend/controller/AgentExecutionStatusController.java#L26) · [错误信封](../backend-java/src/main/java/com/shoppilot/backend/common/web/ApiErrorWriter.java#L25) · [SSE Writer](../backend-java/src/main/java/com/shoppilot/backend/controller/ChatSseWriter.java#L65)

**设计建议，待批准。** 版本使用 URL 路径隔离。V1 保留三个必填字段和既有幂等语义。V1 POST 新请求若命中同一会话有效 OPEN 或 CLAIMED，在鉴权和既有同键检查后、创建 USER/执行前返回 **409 CLARIFICATION_PENDING**。同会话不能用 V1 发送普通新聊天，其他会话及未处于活动澄清的会话正常。已过期的 OPEN 不阻挡新请求。V1 不隐式回答、关闭或替代澄清。V1 V14 仍可读已提交模板正文和消息 ID，无消费信息。V1 V16 对 v2 专属终态返回 **409 CLIENT_PROTOCOL_UPGRADE_REQUIRED**，`data=null`，同归属及权限检查在前，其他终态保持原格式。

V2 提交入口建议为 `POST /api/v2/chat/stream`，顶层固定 `conversation_id,client_request_id,content,action`，按动作决定是否必须出现 `clarification_ref:{id,version}`。业务 ID 和版本按规范使用正整数十进制字符串，澄清 ID 使用规范 UUID。

| 动作 | 关联字段及交付 |
|---|---|
| TURN | 禁止携带关联。有活动 OPEN/CLAIMED 时返回 409 CLARIFICATION_PENDING，其他情况独立判断自然语言话题关系 |
| NEW_TOPIC | 禁止携带关联。以当前 USER 开新根，有 OPEN 时同事务关闭为 SUPERSEDED，活跃 CLAIMED 时不能抢占 |
| ANSWER | 澄清 ID 与版本必填。只对同归属有效 OPEN 认领，当前原文由本轮执行保存 |
| ABANDON | 澄清 ID 与版本必填。有效 OPEN 由 Java 原子关闭，写固定确认消息，零模型与工具 |

| 建流前结果 | HTTP / code | data |
|---|---|---|
| 非法动作、额外字段、ID/版本缺失或格式非法 | 400 PARAM_INVALID | null |
| 登录失效、当前权限不足 | 401 AUTH_REQUIRED 或现行授权错误 | null |
| 未找到或不属于当前商家、用户、会话 | 404 RESOURCE_NOT_FOUND，对伪造 ID 统一 | null |
| V1/V2 普通新请求遇活动澄清 | 409 CLARIFICATION_PENDING | null，V1 不暴露引用 |
| V1 V16 读取同归属 v2 专属终态 | 409 CLIENT_PROTOCOL_UPGRADE_REQUIRED | null |
| 同归属版本陈旧、已被消费、关闭或已替代 | 409 CLARIFICATION_CONFLICT | null，当前引用另经鉴权读回 |
| 同归属等待已过期 | 409 CLARIFICATION_EXPIRED | null |
| 当前会话执行活跃、不能抢占 CLAIMED | 409 CONVERSATION_BUSY | 沿用同归属既有定位，缺定位时为 null |
| 同键、同指纹已提交，以及同键不同指纹 | 409 EXECUTION_ALREADY_EXISTS 或 REQUEST_CONTENT_CONFLICT | 仅给出同归属已存在执行 ID 及对应版本状态路径 |
| Start 结果无法确认或存储不可用 | 503 DATA_SERVICE_UNAVAILABLE | 可提供已知且同归属的执行定位，否则 null，按客户端键做后续查询 |

以上新增错误码是待批准的设计名称。V1 待澄清错误样例采用公共五字段信封。

```json
{
  "code": "CLARIFICATION_PENDING",
  "message": "当前会话有待处理的澄清，请使用支持澄清的客户端。",
  "data": null,
  "timestamp": "2026-12-02T06:03:00.000Z",
  "requestId": "d1857b9c-8db9-44a2-b747-db27d5bf2bec"
}
```

| 结果 | 建议终态与 `result_kind` | 提交后事件及公开状态 |
|---|---|---|
| 查询或普通有据应答 | `SUCCEEDED / ANSWER` | 有合法来源时可 `sources → delta → done`，没有来源时无 `sources`。业务是否成功仍由既有核验决定 |
| 新澄清问题或有效部分回答 | `CLARIFY_REQUIRED / CLARIFICATION` | `delta → done`，零 `sources`、不发通用错误事件。done 含已提交的澄清引用、缺项和到期时间 |
| 可重答的无效回答 | `CLARIFY_REQUIRED / CLARIFICATION_RETRY` | `delta → done`，Java 固定模板，携带原 ID 新版本，零 `sources` |
| 放弃确认 | `CLARIFY_CLOSED / CLARIFICATION_CLOSED` | Java 生成 `delta → done`，零 `sources`、无可消费引用，不视为业务查询成功 |
| 失败或中断 | 既有失败终态，`result_kind=FAILURE` | 既有 `error → done`。未获确认时 `persisted=false`，零成功或澄清正文、来源及可消费引用 |

**沿用现有公开事件类型。** v2 done 固定公共信封 `requestId,execution_id,conversation_id,seq,timestamp`，保留 `status,duration_ms,prompt_tokens,completion_tokens,assistant_message_id,persisted`，新增 `result_kind,clarification`。`clarification` 仅在已确认提交的澄清或重答请求事件中出现有效数据，其他 done 显式 null。`persisted=true` 只表示相应终态及关联写入已被确认。提交未知用现行失败语义的 `error → done`、`persisted=false`、空助手及澄清引用。旧 v1 不增加字段。

建议 v2 只读恢复接口如下。均在 Java 核对登录、商家、用户及会话后读取 MySQL，越权统一 404，读回不会提交或继续执行。

| 路径 | 返回 |
|---|---|
| `GET /api/v2/conversations/{conversation_id}/clarification` | 当前 `state=OPEN|CLAIMED|NONE`。OPEN 含可用 `id,version,missing_slots,expires_at,assistant_message_id`。CLAIMED 只返回当前认领执行定位，无可回答引用。无有效 OPEN 时，包括已过期或消费，不暴露可消费字段 |
| `GET /api/v2/conversations/{conversation_id}/messages` | 原分页消息加已提交结果种类和关联提示。旧澄清可展示文本，消费需以当前澄清接口为准 |
| `GET /api/v2/agent-executions/{execution_id}` | 执行状态、终态、`result_kind`、助手 ID 和耗时，用于已知 ID 的恢复。仅展示该执行已提交的结果，不发可消费旧版本 |
| `GET /api/v2/conversations/{conversation_id}/executions/by-client-request-id/{client_request_id}` | 以原客户端键找同归属 execution，返回执行状态及状态路径。尚未可见的提交不得由一次 404 推断为回滚 |

断线若未拿到任何 SSE，先按原客户端键读回。已知执行 ID 时按 ID 查。已提交但没收到正文或引用时，从消息、执行和当前澄清查询恢复。只有当前状态 OPEN 的最新版本允许回答。过期或已消费引用按上表冲突处理。投递方若重传原请求，Start 比较原指纹并定位已有执行，无重复模型、工具或 Grant。若第一次请求仍在提交核实，客户端继续读回，不能自动重放写操作来恢复历史结果。

## 7. 跨语言契约

建议内部 Profile **`p11-context-v1`**，服务端显式启用，沿用 `X-ShopPilot-Internal-SSE` 的双端精确匹配。P01 请求与响应也携带相同 Profile 断言，由 Java 核对已持久的执行协议版本。J01、P01、终帧分别按 Profile 选严格模型，缺字段、未知字段、重复键、未知版本、版本错配均拒绝，无静默降级。旧 Profile 继续使用现有形状。

| 对象 | 新版本严格形状及约束 |
|---|---|
| J01 | 保留执行、会话、用户、商家、当前问题和期限六字段。新增 `context_binding:{version,action,history_cursor,user_message_id,user_seq,turn_time_anchor,clarification_ref}`。无澄清引用时显式 null。ANSWER 的内部引用形状为 `{id,submitted_version,claim_version}`。此 Profile 不发送旧 `history` 或空占位 `resolved_context`。身份、动作和绑定均为与 P01 的一致性断言 |
| P01 | 保持只读与当前 CHAT Grant 核验，返回持久化的 `context_binding`、`context_projection`、`clarification_projection` 及本次投影的 `projection_digest`。锚从 Start 读取，`server_time` 仍是实时且只用于有效性和预算。无快照为 `snapshots:[]`，非 ANSWER 的澄清投影为 null |
| Python ContextProjection | `version,history_cursor,eligible_source,snapshots[]`。`eligible_source` 为空或指向同话题唯一可继承项。每项含 `ref,approved_context`，不可继承项仅供最小化关系判断，其中 `approved_context` 为空。引用含来源 execution、USER ID/序号、快照 Schema 及策略版本和摘要。校验唯一性、顺序、早于当前 USER、同话题及约束字段，投影与 P01 身份绑定 |
| ClarificationProjection | `id,version,origin_execution_id,origin_user_message_id,asked_by_execution_id,clarification_message_id,step_no,missing_slots,confirmed_context,expires_at,claimed_by_execution_id`。仅回当前认领的 ANSWER，消费者须等于本轮 execution，版本为认领后的版本，与公开提交版本有明确的 +1 关系 |
| 模型候选 | 两阶段分别输出本轮意图、话题关系、明确字段或否定、证据引用、可选一个投影内快照引用、可补齐的缺项和有界原因。只允许引用已登记的当前 USER 段或受信投影索引。模型不能构造归属、权限、授权、时间锚、工具 URL、未登记来源或澄清 ID |
| Python → Java 新终帧 | 区分普通答案、新澄清、可重答的无效回答、失败。澄清决定载荷为 `binding,projection_digest,relation_proposal,source_ref,missing_slots,confirmed_context,reason`，有认领则绑定原 ID 和认领版本。无效回答用有界原因 `UNSUPPORTED_METRIC` 等。Python 不传模板正文、可消费新 ID、业务回执或公开来源。批准经营结果附时间语义证据及工具引用，Java 自权威证据重建最终快照 |

新增 ID 以规范十进制字符串或规范 UUID 表示，时间一律 UTC 毫秒。快照及投影摘要建议用 SHA-256，按固定字段顺序及 UTF-8 长度前缀编码，明确 null、数组顺序及字段边界。投影摘要覆盖不可变锚、USER 摘要、绑定、有效来源及有序候选，排除实时 `server_time`。Java 在出站许可和 Finish 从 MySQL 重建并对照证据。来源减少、投影不一致或失效时拒绝，禁止按 Python 回传字段补齐。摘要不授予权限。Python 不直接写澄清和快照。

示例请求和结果省略公共 SSE 信封，只用于说明本设计的字段归属。客户端回答携带看到的版本 `1`，内部 P01 认领版本为 `2`。若已补齐指标而仍缺日期，后继状态在 Finish 提交后有自己的 ID 和版本 `1`。

```json
{
  "conversation_id": "701",
  "client_request_id": "75d319a6-d4da-4eb6-8cce-1af2c9404627",
  "content": "销售额",
  "action": "ANSWER",
  "clarification_ref": {"id": "3c911bd0-8df4-4d52-a910-e6a4c793ec18", "version": "1"}
}
```

```json
{
  "status": "CLARIFY_REQUIRED",
  "result_kind": "CLARIFICATION",
  "persisted": true,
  "assistant_message_id": "311",
  "clarification": {
    "id": "c3b10425-af9d-430e-bcdc-a851a8ca2733",
    "version": "1",
    "missing_slots": ["TIME_RANGE"],
    "expires_at": "2026-12-02T06:15:00.000Z"
  }
}
```

双阶段必须证明同一明确目标和合并含义，拒绝不同来源、版本不一致、无可核验的引用、以旧模型自由文本补字段及拼接候选。旧 Prompt、默认模式和知识证据不变。保留 J01 实体 1 MiB 硬上限，投影另受第 2.2 节建议上限。保留单轮 180 秒、单模型 60 秒、最多 6 次模型调用和 5 次工具调用。澄清等待阶段不占用执行或模型预算。

### 7.1 Business Metric & Time Semantics Contract

**源码已证实。** SQL 读 `orders`，按 `merchant_id` 限定，过滤 `paid_at IS NOT NULL AND paid_at >= start AND paid_at < end`，按上海业务日分组。没有额外订单状态谓词，不联结退款表或订单明细。服务对日汇总再合计，用精确十进制表示 CNY，并返回 `sales_amount`、`paid_order_count` 和 `basis=PAID_AT_GROSS`。退款统计读取另一条按退款成功时间和状态的 SQL。 [销售 SQL](../backend-java/src/main/java/com/shoppilot/backend/mapper/AnalyticsMapper.java#L19) · [退款 SQL](../backend-java/src/main/java/com/shoppilot/backend/mapper/AnalyticsMapper.java#L53) · [服务汇总](../backend-java/src/main/java/com/shoppilot/backend/service/AnalyticsService.java#L89) · [销售 DTO](../backend-java/src/main/java/com/shoppilot/backend/vo/SalesSummaryView.java#L7)

| 指标或口径 | 当前真实语义 |
|---|---|
| GROSS_SALES_AMOUNT | `SUM(orders.paid_amount)`。取支付金额快照，不取 `order_amount`、净额或退款额 |
| PAID_ORDER_COUNT | 合格支付时间内一条订单行计一笔，使用 `COUNT(*)`。依据 `paid_at` 是否落入区间，不按当前状态、商品件数、支付流水笔数或退款次数计 |
| PAID_AT_GROSS | 按原支付时点统计毛额与支付订单数。既不减部分退款，也不扣全额退款，不把原单移到退款日期。当原订单仍满足 `paid_at` 谓词时，全额退款订单也计入 |

在一笔 100.00 CNY 部分退 30.00、另一笔 50.00 CNY 全退，且两笔支付均落入同一统计区间的例子中，销售仍为 150.00 CNY、支付订单 2 笔。退款表的成功金额、笔数和去重订单数可由独立退款 API 计算，该 API 不使 Agent 获得退款工具授权。

**源码已证实。** `get_sales_summary` 只接受起止 UTC 时间及上海时区，不含指标选择参数。Worker 对照程序批准的区间。V003 在 Analytics 前写认领，保存确切实参和权威结果。Real Finish 独立匹配工具标识、序号、状态和实参，锁定复读回执，校验半开边界、CNY、`PAID_AT_GROSS`、金额、计数与数据标志。现有渲染同时写金额和笔数，无法独立从回执得知用户本轮只选择了哪一指标。 [工具定义及 Worker](../agent-python/app/workers/sales_summary_tool.py#L16) · [Worker 区间防篡改](../agent-python/app/workers/agent_worker.py#L402) · [V003](../database/migrations/V003__add_agent_tool_receipt.sql#L2) · [Finish 回执复核](../backend-java/src/main/java/com/shoppilot/backend/service/AgentResultEvidenceVerifier.java#L153) · [结果校验与渲染](../backend-java/src/main/java/com/shoppilot/backend/service/AgentResultEvidenceVerifier.java#L271)

**设计建议，待批准。** 仍以一份工具结果取得两项权威事实。由 Java 依据双方接地、当前原文与可信前序复核本轮获准指标，再从权威事实选展示字段。上下文快照只记录已批准指标。无须扩大 P02 参数或授权。无法独立证明指标选择，不发布仅该指标的成功或保存可继承快照。利润、净额、未明确口径的订单数和额外筛选不默认为毛额或支付订单数。

**源码已证实。** 当前 Resolver 支持最近 N 个完整自然日、昨天、上个月等以及明确日期区间。它用上海日历边界生成 UTC 毫秒半开区间，最近 N 个完整日结束于今天零点。Agent 的日期上限保持 366 天，现有 Tool/Java 区间校验仍适用。自然日解析沿用 1992 年起的固定 UTC+08:00，旧行为不变。 [Resolver](../agent-python/app/semantics/temporal_resolver.py#L32) · [原文时间接地](../agent-python/app/semantics/grounding.py#L156) · [P02 范围](../agent-python/app/schemas.py#L29) · [Java 范围](../backend-java/src/main/java/com/shoppilot/backend/dto/StatisticsQuery.java#L35)

**新 Profile 建议范围，待批准。** 令 T 为本轮 `turn_time_anchor`，D0 为 T 所在上海自然日的零点。下表区间均最终转换为 UTC 毫秒。

| 表达 | 语义及首版决定 |
|---|---|
| 最近 7 × 24 小时 | 滚动 `[T-168h,T)`。不同于完整自然日，当前自然语言 Resolver 无此类型，首版澄清或请提供明确端点 |
| 最近 7 个完整自然日 | `[D0-7天,D0)`。支持。「最近七天」沿用现行完整自然日语义，省略今天 |
| 最近 7 个自然日，包含今天 | 起点应为 `D0-6天`，右端可能指当前时刻或今天结束，不能用完整 7 日替代。首版澄清并要求明确范围 |
| 昨天 | `[D0-1天,D0)`，支持 |
| 上个月 | 上一上海自然月首日零点到本月首日零点，支持，月份天数按实际月份 |
| 最近一个月 | 可能指 30 天、滑动月或上个自然月。首版澄清，不能替换为上个月 |
| 其他已接地支持 | 前天、今天或本周或本月截至锚点、上周、最近 1–366 个完整自然日、最近半个月的 15 个完整自然日、现有明确上海日期区间或 UTC 端点。按现有 Resolver 接地、合法性和空区间限制处理 |

明确日期与 UTC 两端应由程序生成或验证。遇到端点冲突、含今天或滚动表达无法解释、区间非法、范围不足或没有可继承指标时，澄清或沿用已有安全失败。拒绝前不得派发对应统计工具。

## 8. 业务时序

图中的 Java 写操作均以 MySQL 为权威。内部进度可以先到，所有对外结果正文、来源和可消费标识只能在相应提交确认后发送。建流前校验失败返回 HTTP 错误，未建立 SSE 时不会伪造终帧。

### 8.1 正常单轮经营查询

```mermaid
sequenceDiagram
    participant U as 客户端
    participant J as Java
    participant D as MySQL
    participant P as Python
    U->>J: TURN 昨天的销售额
    J->>D: Start 写 USER 与 RUNNING
    D-->>J: 提交确认
    J->>P: 新 Grant 与 J01
    P->>J: P01 读本轮原文和 Start 时间锚
    P->>P: 独立解释复核及解析 UTC
    P->>J: 获已提交的起送许可后，经 P02 查询
    J->>D: 写本轮 V003 回执
    P->>J: 经校验的完整终帧
    J->>D: Finish 保存正文、终态和快照
    D-->>J: 提交确认
    J-->>U: delta → done
```

### 8.2 多轮指标继承

```mermaid
sequenceDiagram
    participant U as 客户端
    participant J as Java
    participant D as MySQL
    participant P as Python
    U->>J: TURN 那昨天呢
    J->>D: Start 绑定同话题及本轮 USER
    D-->>J: 提交确认
    J->>P: J01 携带本轮绑定和新 Grant
    P->>J: P01
    J->>D: 读取仍有效的已提交快照
    J-->>P: 已确认销售额指标和 Start 时间锚
    P->>J: 经起送许可继承指标并按本轮昨天查询 P02
    J->>D: 核验本轮证据并保存新快照和正文
    D-->>J: Finish 提交确认
    J-->>U: 本轮已提交的昨天销售额
```

### 8.3 本轮时间覆盖旧区间

```mermaid
sequenceDiagram
    participant U as 客户端
    participant J as Java
    participant D as MySQL
    participant P as Python
    U->>J: TURN 那上个月的呢
    J->>D: Start 保存本轮
    D-->>J: 提交确认
    J->>P: J01
    P->>J: P01 取历史指标与本轮 Start 锚
    P->>P: 当前相对日期整组覆盖两端
    P->>J: 经起送许可，仅以新 UTC 区间请求 P02
    J->>D: Finish 核验并持久化新范围
    D-->>J: 提交确认
    J-->>U: delta → done
```

### 8.4 首次主动澄清

```mermaid
sequenceDiagram
    participant U as 客户端
    participant J as Java
    participant D as MySQL
    participant P as Python
    U->>J: TURN 昨天的订单有多少
    J->>D: Start 保存原始 USER 与执行
    D-->>J: 提交确认
    J->>P: J01 与本轮 Grant
    P->>J: P01 后双阶段证明缺指标，零工具
    J->>D: Finish 原子写 OPEN、ASSISTANT、终态、审计
    D-->>J: 提交确认
    J-->>U: 模板 delta → 含引用的澄清 done
```

### 8.5 澄清回答并完成查询

```mermaid
sequenceDiagram
    participant U as 客户端
    participant J as Java
    participant D as MySQL
    participant P as Python
    U->>J: ANSWER 支付订单数与澄清 ID、版本
    J->>D: Start 写回答 USER、绑定及 CLAIMED
    D-->>J: 提交确认
    J->>P: J01 与新 Grant
    P->>J: P01 确认原问题与认领版本
    P->>J: 双阶段批准并获起送许可后经 P02 查询
    J->>D: Finish 核验本轮 V003，写 CONSUMED、快照、ASSISTANT 和终态
    D-->>J: 提交确认
    J-->>U: delta → 业务 done
```

### 8.6 多字段连续澄清

```mermaid
sequenceDiagram
    participant U as 客户端
    participant J as Java
    participant D as MySQL
    participant P as Python
    U->>J: ANSWER 销售额，绑定第一问
    J->>D: Start 认领第一问
    D-->>J: 提交确认
    J->>P: J01 和新 Grant
    P->>J: 经 P01 和双阶段确认指标，仍缺日期
    J->>D: Finish 消费第一问并写后继 OPEN 和日期模板
    D-->>J: 提交确认
    J-->>U: delta → 含新引用的 done
    Note over U,D: 父引用失效。后继不延长原目标期限，未派发工具
```

### 8.7 用户放弃

```mermaid
sequenceDiagram
    participant U as 客户端
    participant J as Java
    participant D as MySQL
    U->>J: ABANDON 与当前引用
    J->>D: 锁会话，核验版本，本地原子写 CANCELLED 和确认消息
    D-->>J: 提交确认
    J-->>U: 固定确认 delta → CLARIFICATION_CLOSED done
    Note over J,D: 零 Grant、零模型、零工具
```

### 8.8 用户换题

```mermaid
sequenceDiagram
    participant U as 客户端
    participant J as Java
    participant D as MySQL
    participant P as Python
    U->>J: NEW_TOPIC 退货规则是什么
    J->>D: Start 写 SUPERSEDED、话题根和新 USER
    D-->>J: 提交确认
    J->>P: 新 Grant 与 J01
    P->>J: P01 后独立核验，经起送许可才进入知识路径
    J->>D: Finish 按 P05/HMAC 和文档状态复核
    D-->>J: 提交确认
    J-->>U: 有证据时 sources → delta → done
```

### 8.9 两个回答竞争

```mermaid
sequenceDiagram
    participant A as 客户端 A
    participant B as 客户端 B
    participant J as Java
    participant D as MySQL
    A->>J: ANSWER 当前 ID v1
    B->>J: ANSWER 当前 ID v1
    J->>D: A 先锁会话并写 CLAIMED v2
    D-->>J: A 提交确认
    J->>D: B 在会话锁下重读
    D-->>J: 当前已认领或版本不符
    J-->>B: 建流前冲突，无执行或工具派发
    J->>D: A 完成后写唯一合法 Finish
    D-->>J: Finish 提交确认
    J-->>A: 已持久化终帧
```

### 8.10 过期

```mermaid
sequenceDiagram
    participant U as 客户端
    participant J as Java
    participant D as MySQL
    U->>J: 截止点到达后提交旧 OPEN 的 ANSWER
    J->>D: 会话锁下核对 UTC 和版本，记录 EXPIRED
    D-->>J: 提交确认
    J-->>U: 建流前过期响应，无正文、Grant、工具和引用
```

### 8.11 Java 或 Python 重启后恢复

```mermaid
sequenceDiagram
    participant U as 客户端
    participant J as 重启后的 Java
    participant D as MySQL
    participant P as 重启后的 Python
    U->>J: 版本化会话读回
    J->>D: 核对当前用户和已提交澄清记录
    D-->>J: 已提交且有效的 OPEN
    J-->>U: 最新可回答版本
    U->>J: ANSWER
    J->>D: 重新走本轮 Start
    D-->>J: 提交确认
    J->>P: 本轮新 Grant
    P->>J: P01 按本轮读取
    J->>D: Finish 原子收敛
    D-->>J: 提交确认
    J-->>U: 终帧
    Note over J,D: 若读到原 CLAIMED，先核对原执行及期限，无后台重放
```

### 8.12 Finish COMMIT UNKNOWN

```mermaid
sequenceDiagram
    participant U as 客户端
    participant J as Java
    participant D as MySQL
    J->>D: Finish 写执行、消息、状态转换和快照
    D--xJ: 提交回执丢失
    J->>D: 独立事务按统一锁序核验
    alt 验证已提交
        D-->>J: 终态、消息和状态证据一致
        J-->>U: 已确认的 delta 与 persisted=true 的 done
    else 回滚或仍 UNKNOWN
        D-->>J: 无成功证明
        J-->>U: error → persisted=false 的 done
        Note over J,U: 无正文、来源、可消费引用，允许按执行 ID 读回
    end
```

### 8.13 无效回答后恢复同一澄清

```mermaid
sequenceDiagram
    participant U as 客户端
    participant J as Java
    participant D as MySQL
    participant P as Python
    U->>J: ANSWER 利润，提交 OPEN v1
    J->>D: Start 认领同一 ID，写 CLAIMED v2
    D-->>J: 提交确认
    J->>P: J01 及本轮 Grant
    P->>J: P01 后独立判断为不支持，未获起送许可
    J->>D: 核实零派发，写 OPEN v3、重答消息及审计
    D-->>J: Finish 提交确认
    J-->>U: delta → CLARIFICATION_RETRY done，同 ID v3
```

### 8.14 出站证据无法核实

```mermaid
sequenceDiagram
    participant U as 客户端
    participant J as Java
    participant D as MySQL
    participant P as Python
    J->>D: 已提交 CLAIMED
    J->>P: J01 与本轮 Grant
    P->>J: 超时、断流或工具回执 UNKNOWN
    J->>D: 独立核对终态、许可与实际工具证据
    alt 可确认失败终态但不能证明零派发
        J->>D: 同事务安全关闭
        D-->>J: 提交确认
        J-->>U: 已持久化失败，无可回答引用
    else 终态或提交仍无法确认
        D-->>J: 证据不足，保持 CLAIMED 待核实
        J-->>U: 非确认失败，无正文或引用
    end
```

### 8.15 Start 与 P01 跨上海零点

```mermaid
sequenceDiagram
    participant U as 客户端
    participant J as Java
    participant D as MySQL
    participant P as Python
    U->>J: TURN 昨天销售额
    J->>D: 上海 23:59 接受，写不可变时间锚
    D-->>J: Start 提交确认
    J->>P: J01 与本轮 Grant
    P->>J: 上海次日 00:01 调 P01
    J-->>P: 返回原锚及实时 server_time
    P->>J: 两阶段用原锚，依起送许可及 P02 核验
    J->>D: Finish 核验权威两端及回执
    D-->>J: 提交确认
    J-->>U: 已提交结果
```

### 8.16 SSE 尚未到达即断开

```mermaid
sequenceDiagram
    participant U as 客户端
    participant J as Java
    participant D as MySQL
    U->>J: 提交 TURN 和客户端幂等键
    J->>D: Start 与 Finish 各自确认提交
    J--xU: 澄清正文或引用未送达
    U->>J: 按原客户端键查询
    J->>D: 授权范围内查已提交执行
    D-->>J: 已提交消息和执行定位
    U->>J: 查询活动澄清状态
    J->>D: 查同会话当前状态、版本与期限
    D-->>J: 当前已提交状态
    J-->>U: 仅在有效 OPEN 时返回当前引用
    Note over U,D: 已消费或过期无引用。读回零模型、零工具
```

## 9. 测试与验收矩阵

代码、协议、真实模型与生产准入分别验收。本批仅登记断言。下表所有成功测试都要同时观察 MySQL 已提交证据及事件实际发送顺序。测试 P02 次数指新执行的真实派发边界，不把已提交的旧回执或内部建议计作派发。隔离 HTTP 和实库测试须依仓库批准的专用 MySQL、Redis 环境进行，模型和知识数据使用离线替身。本设计阶段未执行这些用例。

| 族 | 测试场景 | 状态和库内断言 | 工具与 SSE 断言 |
|---|---|---|---|
| 语义 | 那昨天呢、固定时钟、跨月跨年、闰日和上海零点 | SUCCEEDED，一条当前执行快照，UTC 精确匹配且来源指向同话题历史 | 当前 P02 一次。提交前零最终正文 |
| 语义 | 仅切换为支付订单数、按刚才的范围再查 | SUCCEEDED，旧绝对 UTC 两端原样，指标按当前明确字段保存 | 新 P02 一次，结果不引用旧回执。展示按获批指标选择 |
| 语义 | 新绝对或相对区间整组覆盖、当前否定替换 | SUCCEEDED，新快照两端及上海时区与本轮证据一致 | P02 一次，仅带新范围。禁止半区间混合 |
| 语义 | 约束、否定、政策失效或口径不明 | 现有工具无法表达时 FAILED 或有界 CLARIFY_REQUIRED，零成功快照 | 零 P02。澄清时只发提交模板及 done |
| 语义 | 多指标冲突、混合目标、缺历史、历史中断 | 可补字段才新建一条 OPEN；其余 FAILED。无已验证来源不回退 | 零工具。无批准的内容不输出 |
| 语义 | 新话题、改问知识、旧状态被替代 | 原 OPEN 为 SUPERSEDED，新话题绑定独立。旧引用不能恢复 | 原目标零工具，新问题仅按相应现有能力执行 |
| 话题 | 销售 → 成功纯寒暄 → 那昨天呢 | 透明寒暄；唯一旧源有效则 CONTINUE，快照与新时间一致 | P02 一次，确认提交后发布 |
| 话题 | 销售 → 知识成功/无证据/FAILED/缺快照/旧版本 → 那昨天呢 | 对每种边界验证最近有效销售仍不可见；有合法缺项才 OPEN | 下一轮零 P02，不发布旧经营结果 |
| 话题 | 销售 → 知识 → 昨天销售额；双阶段关系或引用分歧 | 完整新问独立建立经营根。分歧为 AMBIGUOUS 或协议错误，无继承快照 | 前者 P02 一次且实参只来自当前。分歧零业务出站 |
| 安全 | 跨商家、跨用户、跨会话或伪造 ID | 统一不可见，零新执行、零认领、零来源泄露 | 零模型和工具，建流前拒绝 |
| 安全 | 伪造版本、来源顺序、已修订或撤权快照、历史注入 | 公开陈旧版本拒绝。非法内部投影失败。字面正文不能改变权限。无无效快照或认领写入 | 零越权工具，零成功正文。可核验的新澄清只经正常 Finish |
| 安全 | 旧 Grant、旧工具回执、绕过核验的伪造成功或澄清 | 现行执行绑定、证据、角色不符时拒绝。零新增成功快照或澄清状态 | 零新越权派发，零公开成功、模板或来源 |
| 并发 | 两个回答、过期与认领竞争、放弃或换题与答复竞争 | 至多一条合法认领和一条后继。若过期或放弃先提交则零认领。失败者不新增 USER 或执行 | 至多一次获准 P02；失败方建流前冲突，无终帧 |
| 并发 | 同幂等键重传、同键改原文、ID、版本或动作 | 同指纹定位原执行，不同指纹拒绝。零重复消息、认领、Grant。结束锁后已终态不修改 | 重传方零工具，已提交结果经读回获取 |
| 并发 | 重复 Finish、认领版本变化、消息与快照写入故障 | 一条终态、一条 ASSISTANT、至多一条快照和一次有效消费。回滚不额外推进会话序号 | P02 现有幂等保持。仅已确认结果可发布 |
| 事务故障 | Start、出站许可或 Finish 提交回执丢失；P01 读回未知 | 比对执行、USER、不可变锚、许可、澄清转移审计、快照和消息。P01 只读未知不产生新锚或提交状态 | 启动与许可未确认不派发，P01 不回退，无未确认正文或引用 |
| 生命周期 | Python 重启、Java 重启、Redis 丢失测试夹具 | OPEN 从 MySQL 恢复；缺当前登录或 Grant 不开放权限；CLAIMED 以实际执行及期限收敛 | 重启或读回不自动派发。获准新回答用新 Grant |
| 生命周期 | Provider 超时、SSE 断流、等待过期、用户放弃 | 可证无派发才允许新版本 OPEN。无法确认时关闭或保持待核实。已过期/放弃拒绝后续消费 | 放弃或过期零模型和工具。断流不影响已确认事实，不误报资源关闭 |
| 生命周期 | 利润无效，等待有效且有零派发证明 | 同 ID 的 OPEN v1 → CLAIMED v2 → OPEN v3，旧提示原样、写一条固定重答 ASSISTANT，步号不变 | 零业务工具，提交后 delta → CLARIFICATION_RETRY done，携带 v3 |
| 生命周期 | 销售额有效但缺日期、超出批准次数、已过期 | 只在合法期限和步数内消费旧记录并原子新建后继 OPEN v1；沿用原根及截止，无效超限走已定义安全失败 | 未补齐全条件零业务工具；提交后只返回后继引用 |
| 生命周期 | P02 UNKNOWN、P05 前 Embedding 已获许可、Profile 路径不能证全 | 不允许回 OPEN。终态可核实则安全关闭，否则 CLAIMED 待核实 | 零新增派发，零可回答引用，Provider 清理独立观察 |
| 时间 | 23:59 接受、次日 00:01 P01、重复读、晚获锁、锚篡改 | 新旧 Profile 得到第 5.1 节各自区间；重复读保持锚；锚不符拒绝，无错快照 | 权限和剩余预算按实时 server_time，错锚零错误派发 |
| 时间 | 最近 168 小时、7 完整日、包含今天、昨天、上个月、最近一个月 | 已支持范围按第 7.1 节精确保存；滚动或歧义请求澄清、无成功快照 | 明确且合法的范围 P02 一次，其他零派发 |
| 指标 | 部分/全额退款、同店及异店数据、左右边界订单、只查支付笔数 | 原支付额和计数符合 SQL，退款不迁入支付日期；快照只含实际批准指标 | 一次 P02，Java 对照回执仅展示批准指标 |
| 恢复 | 发起后无执行 ID 就断线、已提交但没收到澄清引用 | v2 可按客户端键读回同一执行。只有活动 OPEN 才有最新引用。重复请求仍定位原执行 | 恢复接口零模型、零工具。旧版本不能误消费或续跑 |
| 兼容 | 旧规则、旧 LLM、Batch 02、Batch 03 | 默认模式不变。旧协议拒绝额外字段。原正确工具、状态和 DB 消息行为保持 | 旧模型预算、规则零调用拒绝和既有公开事件顺序保持 |
| 兼容 | Phase 10 RAG、P05/HMAC、V14/V15/V16、版本错配 | 知识来源和权限照旧复验。v1 与 v2 各读对应形状，v2 专属终态按批准策略向旧客户端表达 | v1 不接收澄清机器字段。合法知识来源只在提交后发送，Profile 不匹配零模型 |
| 边界 | UTF-8 和 Token 上限、长快照、未知版本、空投影 | 接收端超限拒绝或按完整对象省略，有需求但无证据则澄清 | 无截断导致的派发。两阶段使用同一投影，调用和取消预算持续生效 |

拿到真实评估授权前，先通过新旧 Profile 反例、隔离 MySQL 状态机和物理 COMMIT 断链测试。历史误拒复验、现实供应商关闭和盲测质量仍受 Phase 11 既有门禁约束。

## 10. 风险矩阵

等级描述启用新协议前应处理的风险，当前实现的历史仅作传输。

| 等级 | 风险和现状 | 设计控制与验收 |
|---|---|---|
| P1 | 历史只带正文，无新协议身份和来源 | P01 结构化最小投影、来源复合归属、Finish 重核当前权限与事实 |
| P1 | 较近历史被跳过，旧统计范围可能被错误复活 | 话题边界、连续性、版本及 no-fallback 检查，显式覆盖和否定 |
| P1 | 隐式把新问题当作回答，或重复消费 | 公开显式关联、版本、CLAIMED、不可变转移日志与幂等指纹 |
| P1 | 只看 P02 回执会把 P05 前的 Embedding 和 Qdrant 误判为零出站 | Java 在实际链路最早 I/O 前保存起送许可。未知或覆盖不完整时保持认领待核实或安全关闭 |
| P1 | P01 跨零点导致查询变日，借旧时间虚增执行预算 | Start 不可变业务锚与 P01 实时预算分离，旧 Profile 保留原行为 |
| P1 | 最近七天表达偷换、误把退款当作毛额扣减或查询错指标 | 依据 SQL 与 Resolver 核对口径，歧义零派发，本轮指标需经 Java 复核再渲染 |
| P1 | 超时、重启和 COMMIT UNKNOWN 使已提交状态不确定 | 同锁序重读，不可变创建与消费证明，禁止盲目重放 |
| P1 | 不完整状态被当作成功，或断线恢复触发重复执行 | 专用终态、提交屏障、认证恢复 GET、客户端键查执行及版本冲突保护 |
| P1 | 可信历史或模型投影被用作授权或旧证据 | 无自由正文或工具参数授权，严格版本和范围，当前 Grant、P02/V003、P05/HMAC 独立维持 |
| P2 | 长历史增加成本、延迟和资源占用 | 双端字节及 Token 限制，不截证据，单 Provider 和现有超时 |
| P2 | 运行维护增加多表和索引，政策更新影响历史合格率 | 按会话锁和有界查询，迁移前核对索引及数据保留，失效默认拒绝 |

## 11. 设计决策登记

状态均为 **待负责人批准**。设计推荐不等同于迁移、公开协议实施或产品参数已冻结。

| ID | 项目与现状 | 备选与推荐 | 理由、风险与审批 |
|---|---|---|---|
| D01 | 会话澄清表，现无持久状态 | JSON 或关系表。**新建独立状态表、转换审计和执行绑定** | 批准迁移、索引、锁序、保留策略及新版起送许可证据 |
| D02 | 执行快照，现有 JSON 正常传空 | 扩展 resolved_context 或独立表。**独立不可变快照表及可信前序** | 批准来源、Java 话题归属、只读扫描停止规则及迁移 |
| D03 | 回答状态，没有认领 | 直接消费或 CLAIMED。**保留 CLAIMED，分开无效回答与有效部分回答** | 批准零派发证据、待核实阻断、同 ID 新版本及原子后继规则 |
| D04 | 公开 V15 三字段，无关联 | v1 增字段、隐式关联或 v2 显式。**v2 显式关联** | 防误关联，需批准动作、幂等语义、API 路径和客户端迁移策略 |
| D05 | 澄清当前被当作失败 | SUCCEEDED 附标志、PARTIAL 或独立终态。**CLARIFY_REQUIRED、CLARIFY_CLOSED；存储 result_kind 区分首问与重答** | 批准状态 CHECK、`CLARIFICATION_RETRY` 固定模板和终帧 |
| D06 | 等待期限，现无 TTL | 产品配置候选 **15 分钟**，同原目标不续期 | 长等待有旧答风险，短等待增加误过期。需批准产品时长 |
| D07 | 连续澄清次数，现无等待状态 | 固定有界或不限。候选 **同原始目标最多 2 问**，可重答不新增步骤也不延长截止 | 批准次数与超限文案 |
| D08 | 历史投影预算，当前只有正文字节限制 | 候选 **4 项、8 KiB、1024 输入 Token**，最多一个可继承项 | 批准实际预算及越过查验上限时默认阻断 |
| D09 | 内部 Profile、时间锚及派发协议 | **p11-context-v1；Start 时同事务写锚；P01 只读** | 批准独立业务锚、实时预算、零出站许可及双端版本和防重放合同 |
| D10 | V14/V15/V16 兼容和 SSE 恢复 | **v1 文本兼容与 409 冲突；v2 版本化读写、按原客户端键恢复** | 批准接口、错误码、同一会话旧客户端受限及纯读回行为 |
| D11 | 多轮区间及展示 | **新表达用本轮锚，纯继承保持 UTC；按已确认指标展示 PAID_AT_GROSS** | 批准支持表达、歧义澄清和从同份 P02 回执展示单项指标 |

**04-C 第一实施批批准记录（2026-12-03）** 负责人批准 D01–D11 在销售额缺时间和显式补答闭环内实施，并追加批准 `POST /internal/v1/tools/sales-summary/permit` 及现有 Python DTO 按本设计第 7 节对齐。V004 数据库验收已经关闭。此批准涵盖四表复用、单次派发、公开 V2、期限及限额、V1 兼容和已确认毛额的显示。历史跨轮继承、部分回答建立后继、完整断线恢复、更广的时间及经营指标、真实 Provider 和生产启用有各自的实施与验收范围。当前接口以 [API 第 19 节](API.md#19-phase-11-主动澄清与销售统计许可)为准。
