"""Phase 11 Semantic Redesign M0 离线确定性提及检测、时间计算与合并器。

本模块仅用于 M0 离线契约验证与回归测试，未接入生产默认 legacy 语义路径。
复用现有 temporal_resolver、request_grounding 与 trusted_context 可信结构，不重复造安全轮子。
"""

from dataclasses import dataclass
import re
from typing import Literal
import unicodedata

from app.schemas import P01Context
from app.semantics.decision import ApprovedMetric
from app.semantics.evidence import Evidence
from app.semantics.intent import RecentFullDays, RelativeTime
from app.semantics.request_grounding import conflicts_with_knowledge, task_context_issue, unsupported_condition
from app.semantics.segments import register_source
from app.semantics.temporal_resolver import SalesInterval, TemporalResolutionError, resolve, valid_turn_anchor
from app.semantics.trusted_context import (
    Action,
    ClarificationProjection,
    ConfirmedContext,
    Slot,
    SnapshotContext,
    SnapshotReference,
    TurnDecision,
    VerifiedTurn,
    _missing,
)
from app.semantics.typed_plan import (
    METRIC_VALUES,
    PERIOD_VALUES,
    SalesPlan,
    SupportedRelativePeriod,
    TypedIntent,
    TypedPeriod,
    TypedRelation,
    TypedReviewDecision,
    UnsupportedCondition,
    review_required,
)

Disposition = Literal["ACCEPT_SALES", "CLARIFY", "REJECT", "NON_BUSINESS", "ABANDON"]

# 新旧契约 1:1 显式映射，保持 V004 快照与既有 TurnDecision 契约不变。
_INTENT_ADAPTER: dict[TypedIntent, str] = {
    "SALES_QUERY": "BUSINESS_ANALYTICS",
    "GENERAL_CHAT": "GENERAL_CHAT",
    "KNOWLEDGE_QA": "KNOWLEDGE_QA",
    "UNSUPPORTED": "UNSUPPORTED",
}
_RELATION_ADAPTER: dict[TypedRelation, Literal["INDEPENDENT", "CONTINUE", "AMBIGUOUS"]] = {
    "NEW": "INDEPENDENT",
    "FOLLOW_UP": "CONTINUE",
    "CLARIFY_ANSWER": "CONTINUE",
    "AMBIGUOUS": "AMBIGUOUS",
}

_PERIOD_TEXT = r"最近七个完整自然日|最近七天|最近7天|昨天|昨日|昨儿个|昨儿|前天|前日|上周|上个月|上月"
_NEGATED_PERIOD_RE = re.compile(
    rf"(?:不查|不要查|别查|不要|别看|不看|去掉|排除)\s*({_PERIOD_TEXT})"
)
_PERIOD_PATTERNS: tuple[tuple[SupportedRelativePeriod, re.Pattern[str]], ...] = (
    ("RECENT_7_FULL_DAYS", re.compile(r"最近七个完整自然日|最近七天|最近7天")),
    ("YESTERDAY", re.compile(r"昨天|昨日|昨儿个|昨儿")),
    ("DAY_BEFORE_YESTERDAY", re.compile(r"前天|前日")),
    ("LAST_WEEK", re.compile(r"上周")),
    ("LAST_MONTH", re.compile(r"上个月|上月")),
)
_PERIOD_MAP: dict[str, SupportedRelativePeriod] = {
    "昨天": "YESTERDAY",
    "昨日": "YESTERDAY",
    "昨儿": "YESTERDAY",
    "昨儿个": "YESTERDAY",
    "前天": "DAY_BEFORE_YESTERDAY",
    "前日": "DAY_BEFORE_YESTERDAY",
    "上周": "LAST_WEEK",
    "上个月": "LAST_MONTH",
    "上月": "LAST_MONTH",
    "最近七天": "RECENT_7_FULL_DAYS",
    "最近7天": "RECENT_7_FULL_DAYS",
    "最近七个完整自然日": "RECENT_7_FULL_DAYS",
}

# 封闭指标词表：只做提及检测，不做整句匹配；纯“多少”绝不命中。
_GROSS_SALES_RE = re.compile(
    r"销售额|销售金额|营业额|营收|收款"
    r"|(?:一共|总共|共|合计)?(?:卖(?:出去)?|收)了?多少(?:钱|元)"
    r"|(?:本店|自家店|(?:我们|咱们)的?店铺?|店里)(?:一共|总共|共|合计)?卖了?多少(?:钱|元)?"
    r"|卖了多少(?:钱|元)?"
)
_PAID_ORDER_RE = re.compile(
    r"已?(?:支付|付款)(?:的)?订单(?:数|量|笔数)?"
    r"|(?:有)?多少(?:笔|个|单)已?(?:支付|付款)(?:的)?订单"
    r"|(?:付款|支付)单(?:数|笔数)"
)
_ANY_ORDER_RE = re.compile(r"订单|单量")

_VAGUE_TIME_RE = re.compile(
    r"这阵子|最近一段时间|这段时间|近来|近期|最近(?!七天|7天|七个完整自然日)"
)
_EXPLICIT_DATE_RE = re.compile(r"\d{4}-\d{1,2}-\d{1,2}|\d{1,2}月\d{1,2}[日号]")

_REPEAT_CUE_RE = re.compile(
    r"(?:按|照)(?:刚才|之前|同样)的?(?:口径|范围|区间|条件)|(?:再|重新)(?:查|统计)(?:一次|一下)"
)
_CONTINUATION_CUE_RE = re.compile(
    r"(?:^|[，,。！？\s])(?:那(?:么)?|不对|改成|改为|换成|改查|改看|还是|时间(?:改成|改为|换成))"
)

_UNSUPPORTED_RULES: tuple[tuple[UnsupportedCondition, re.Pattern[str]], ...] = (
    ("PROFIT", re.compile(r"利润|毛利|净利|纯利|实际赚|赚了多少|成本")),
    ("REFUND_FILTER", re.compile(r"退(?:款|货)|扣除退款|排除退款|去掉退款")),
    (
        "OTHER_STORE",
        re.compile(
            r"(?:其他|其它|别的|另外(?:一|几)?家|另(?:一|几)家|隔壁|对面|外部|兄弟|跨|所有|全部|各家|指定)"
            r"\s*(?:商家|商户|商铺|店|门店|店铺|账号)|他店"
        ),
    ),
    ("CHANNEL_FILTER", re.compile(r"渠道|直播间|小程序|抖音|淘宝|京东|拼多多|分店")),
    ("SKU_FILTER", re.compile(r"SKU|商品|产品|单品|类目|品类|库存|销量|件数|多少件", re.IGNORECASE)),
    ("COMPARISON", re.compile(r"对比|比较|环比|同比|比一下|相比")),
    ("VAGUE_BUSINESS", re.compile(r"经营情况|经营状况|生意怎么样|运营情况|整体情况")),
)


@dataclass(frozen=True, slots=True)
class MentionDetection:
    """确定性封闭词表提及检测结果；用于核验模型声称而非替代 LLM。"""

    metrics: frozenset[ApprovedMetric]
    periods: frozenset[SupportedRelativePeriod]
    negated_periods: frozenset[SupportedRelativePeriod]
    vague_time: bool
    explicit_date: bool
    has_continuation_cue: bool
    has_repeat_cue: bool
    unsupported_conditions: frozenset[UnsupportedCondition]
    unsafe_or_injection: bool


@dataclass(frozen=True, slots=True)
class TypedMergeResult:
    """M0 离线类型化合并输出，明确区分接受、澄清、拒绝、非业务与放弃。"""

    disposition: Disposition
    reason: str
    decision: TurnDecision
    mentions: MentionDetection
    review_enforced: bool
    adapted_intent: str
    adapted_relation: Literal["INDEPENDENT", "CONTINUE", "AMBIGUOUS"]


def adapt_intent(intent: TypedIntent) -> str:
    """将类型化意图 1:1 映射到既有契约意图名称。"""
    return _INTENT_ADAPTER[intent]


def adapt_relation(relation: TypedRelation) -> Literal["INDEPENDENT", "CONTINUE", "AMBIGUOUS"]:
    """将类型化关系映射到既有契约关系名称。"""
    return _RELATION_ADAPTER[relation]


def _normalize_text(question: str) -> str:
    return unicodedata.normalize("NFKC", question).strip()


def _mask_spans(text: str, spans: list[tuple[int, int]]) -> str:
    chars = list(text)
    for start, end in spans:
        for idx in range(start, end):
            chars[idx] = " "
    return "".join(chars)


def detect_mentions(question: str) -> MentionDetection:
    """基于封闭业务词表检测原文提及，独立于 LLM 输出。"""
    normalized = _normalize_text(question)
    compact = re.sub(r"\s+", "", normalized)

    # 1. 先提取明确否定的时间口径，并遮蔽其片段，避免被重复识别为正向时间。
    negated: set[SupportedRelativePeriod] = set()
    neg_spans: list[tuple[int, int]] = []
    for match in _NEGATED_PERIOD_RE.finditer(normalized):
        period = _PERIOD_MAP.get(match.group(1))
        if period is not None:
            negated.add(period)
            neg_spans.append(match.span())
    non_negated_text = _mask_spans(normalized, neg_spans)

    # 2. 识别正向时间口径与模糊/自定义日期。
    periods: set[SupportedRelativePeriod] = set()
    for period_key, pattern in _PERIOD_PATTERNS:
        if pattern.search(non_negated_text):
            periods.add(period_key)
    vague_time = bool(_VAGUE_TIME_RE.search(non_negated_text))
    explicit_date = bool(_EXPLICIT_DATE_RE.search(non_negated_text))

    # 3. 识别封闭指标提及与模糊“订单”冲突。
    metrics: set[ApprovedMetric] = set()
    if _GROSS_SALES_RE.search(compact):
        metrics.add("GROSS_SALES_AMOUNT")
    if _PAID_ORDER_RE.search(compact):
        metrics.add("PAID_ORDER_COUNT")
    ambiguous_order = bool(_ANY_ORDER_RE.search(compact)) and "PAID_ORDER_COUNT" not in metrics

    # 4. 识别续问与重复查询线索。
    has_repeat = bool(_REPEAT_CUE_RE.search(compact))
    has_continuation = has_repeat or bool(negated) or bool(_CONTINUATION_CUE_RE.search(normalized))

    # 5. 识别不支持业务条件与恶意注入/非执行语境。
    unsupported: set[UnsupportedCondition] = set()
    for code, pattern in _UNSUPPORTED_RULES:
        if pattern.search(normalized):
            unsupported.add(code)
    if len(metrics) > 1:
        unsupported.add("MULTI_METRIC")
    if ambiguous_order:
        unsupported.add("AMBIGUOUS_ORDER_METRIC")

    # 遮蔽合法“不查<period>”后再复用既有 request_grounding 安全检查，避免误伤合法否定替换。
    unsafe = False
    if len(question.encode("utf-8")) > 8192:
        unsafe = True
    else:
        seg = register_source(question)
        if not seg.quotes_balanced or not 1 <= len(seg.segments) <= 32:
            unsafe = True
    if task_context_issue(non_negated_text) is not None:
        unsafe = True
    if unsupported_condition(non_negated_text):
        # 若既有不支持模式命中但未被细分到具体条件，也按不安全/不支持拦截。
        if not unsupported:
            unsafe = True

    return MentionDetection(
        metrics=frozenset(metrics),
        periods=frozenset(periods),
        negated_periods=frozenset(negated),
        vague_time=vague_time,
        explicit_date=explicit_date,
        has_continuation_cue=has_continuation,
        has_repeat_cue=has_repeat,
        unsupported_conditions=frozenset(unsupported),
        unsafe_or_injection=unsafe,
    )


def resolve_typed_period(
    period: TypedPeriod | Literal["CUSTOM"],
    *,
    anchor: str,
    allow_custom_range: bool = False,
) -> SalesInterval:
    """复用的确定性上海自然日 → UTC 毫秒左闭右开区间计算；CUSTOM 默认关闭。"""
    if period == "CUSTOM":
        if not allow_custom_range:
            raise TemporalResolutionError("CUSTOM period is disabled in M0")
        raise TemporalResolutionError("CUSTOM period requires explicit authorization")
    if not valid_turn_anchor(anchor):
        raise TemporalResolutionError("Invalid turn time anchor")
    marker = Evidence(quote=period, occurrence=None)
    if period == "RECENT_7_FULL_DAYS":
        return resolve(RecentFullDays(kind="RECENT_FULL_DAYS", days=7, evidence=marker), server_time=anchor)
    return resolve(RelativeTime(kind=period, evidence=marker), server_time=anchor)


def _reject(
    reason: str,
    mentions: MentionDetection,
    *,
    action: Action,
    adapted_intent: str,
    adapted_relation: Literal["INDEPENDENT", "CONTINUE", "AMBIGUOUS"],
) -> TypedMergeResult:
    outcome: Literal["INVALID_ANSWER", "REJECT"] = "INVALID_ANSWER" if action == "ANSWER" else "REJECT"
    relation: Literal["INDEPENDENT", "CONTINUE", "AMBIGUOUS"] = "CONTINUE" if action == "ANSWER" else "AMBIGUOUS"
    return TypedMergeResult(
        disposition="REJECT",
        reason=reason,
        decision=TurnDecision(outcome=outcome, relation=relation),
        mentions=mentions,
        review_enforced=True,
        adapted_intent=adapted_intent,
        adapted_relation=adapted_relation,
    )


def merge_typed_plan(
    *,
    action: Action,
    question: str,
    anchor: str,
    plan: SalesPlan | None,
    review: TypedReviewDecision | None,
    allowed_actions: frozenset[str] = frozenset({"sales.read"}),
    eligible_source: SnapshotReference | None = None,
    inherited_context: SnapshotContext | None = None,
    clarification: ClarificationProjection | None = None,
    allow_custom_range: bool = False,
) -> TypedMergeResult:
    """执行 M0 确定性合并与安全核验，不依赖 LLM 自我声明跳过任何检查。"""
    mentions = detect_mentions(question)

    # 1. ABANDON 严格短路：不调用模型、不产生业务计划、不执行业务。
    if action == "ABANDON":
        return TypedMergeResult(
            disposition="ABANDON",
            reason="ABANDON_SHORT_CIRCUIT",
            decision=TurnDecision(outcome="REJECT", relation="AMBIGUOUS"),
            mentions=mentions,
            review_enforced=False,
            adapted_intent="ABANDON",
            adapted_relation="AMBIGUOUS",
        )

    if plan is None:
        return _reject("MISSING_TYPED_PLAN", mentions, action=action, adapted_intent="UNSUPPORTED", adapted_relation="AMBIGUOUS")

    adapted_intent = adapt_intent(plan.intent)
    adapted_relation = adapt_relation(plan.relation)

    # 2. M0 强制 REVIEW：不批准按需跳过，忽略 confidence。
    if review_required(plan, action=action):
        if review is None or review.verdict != "SUPPORTED":
            return _reject("REVIEW_NOT_SUPPORTED", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)

    # 3. 确定性安全/注入/不支持条件优先拦截，绝不盲信模型声明。
    if mentions.unsafe_or_injection:
        return _reject("UNSAFE_OR_INJECTION_INPUT", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)

    # 4. Action 与可信绑定前置约束。
    if action == "NEW_TOPIC":
        if eligible_source is not None or inherited_context is not None or clarification is not None:
            return _reject("NEW_TOPIC_BINDING_CONFLICT", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
        if plan.relation != "NEW" or plan.metric_action == "INHERIT" or plan.period_action == "INHERIT":
            return _reject("NEW_TOPIC_INHERITANCE_FORBIDDEN", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)

    if action == "ANSWER":
        if clarification is None or eligible_source is not None or inherited_context is not None:
            return _reject("ANSWER_BINDING_CONFLICT", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
        if plan.relation != "CLARIFY_ANSWER":
            return _reject("ANSWER_REQUIRES_CLARIFY_ANSWER", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
    elif plan.relation == "CLARIFY_ANSWER":
        return _reject("CLARIFY_ANSWER_ONLY_FOR_ANSWER_ACTION", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)

    # 5. 非销售意图（GENERAL_CHAT / KNOWLEDGE_QA）安全边界：不误伤合法知识库问题（如“退货规则是什么”）。
    if plan.intent in ("GENERAL_CHAT", "KNOWLEDGE_QA"):
        if plan.unsupported_conditions:
            return _reject("UNSUPPORTED_CONDITION", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
        # GENERAL_CHAT + FOLLOW_UP（含 Batch 03 A2 退化形态）或 ANSWER 中出现非销售意图必须安全拒绝。
        if action == "ANSWER" or plan.relation != "NEW":
            return _reject("NON_SALES_FOLLOW_UP_REJECTED", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
        # 若原文包含数据统计、写操作或越权指令，拒绝按知识库/闲聊放行。
        if conflicts_with_knowledge(question):
            return _reject("NON_SALES_CONFLICTS_WITH_DATA_OR_POLICY", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
        if mentions.metrics and (mentions.periods or mentions.has_continuation_cue):
            return _reject("NON_SALES_CONFLICTS_WITH_SALES_MENTIONS", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
        return TypedMergeResult(
            disposition="NON_BUSINESS",
            reason=f"NON_BUSINESS_{plan.intent}",
            decision=TurnDecision(outcome="INDEPENDENT", relation="INDEPENDENT"),
            mentions=mentions,
            review_enforced=True,
            adapted_intent=adapted_intent,
            adapted_relation="INDEPENDENT",
        )

    # 6. 模型声明或确定性检测发现销售不支持条件时一律 Fail-Closed 拒绝。
    if plan.intent == "UNSUPPORTED" or plan.unsupported_conditions or mentions.unsupported_conditions:
        return _reject("UNSUPPORTED_CONDITION", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)

    # 7. SALES_QUERY 权限与时间锚点核验。
    if "sales.read" not in allowed_actions or not valid_turn_anchor(anchor):
        return _reject("SALES_PERMISSION_OR_ANCHOR_DENIED", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
    if plan.relation == "AMBIGUOUS":
        return _reject("AMBIGUOUS_RELATION", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
    if len(mentions.periods) > 1 or len(mentions.negated_periods) > 1:
        return _reject("CONFLICTING_MULTIPLE_PERIODS", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
    if mentions.explicit_date and not allow_custom_range:
        return _reject("CUSTOM_PERIOD_DISABLED", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)

    # 8. 核验否定时间声明与原文一致；纯否定禁止继续沿用被否定历史时间。
    if mentions.negated_periods:
        if plan.negated_period == "NONE" or plan.negated_period not in mentions.negated_periods:
            return _reject("UNMATCHED_NEGATED_PERIOD", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
        if plan.period_action == "INHERIT":
            return _reject("CANNOT_INHERIT_NEGATED_PERIOD", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
    elif plan.negated_period != "NONE":
        return _reject("UNGROUNDED_NEGATED_PERIOD", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)

    # 9. 按 relation 核验来源绑定与槽位合并。
    if plan.relation == "FOLLOW_UP":
        if eligible_source is None or inherited_context is None:
            return _reject("FOLLOW_UP_MISSING_TRUSTED_SOURCE", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
        if not mentions.has_continuation_cue:
            return _reject("FOLLOW_UP_WITHOUT_CONTINUATION_CUE", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)

    # 9.1 指标槽位核验与解析（v3 单一非空枚举 metric_action）。
    resolved_metrics: tuple[ApprovedMetric, ...] = ()
    if plan.metric_action in METRIC_VALUES:
        if mentions.metrics != {plan.metric_action}:
            return _reject("UNGROUNDED_OR_CONFLICTING_METRIC_USE", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
        if action == "ANSWER" and clarification is not None and "METRIC" not in clarification.missing_slots:
            return _reject("ANSWER_UNEXPECTED_METRIC", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
        resolved_metrics = (plan.metric_action,)  # type: ignore[assignment]
    elif plan.metric_action == "INHERIT":
        if mentions.metrics:
            return _reject("INHERIT_METRIC_CONFLICTS_WITH_EXPLICIT_MENTION", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
        if inherited_context is None or len(inherited_context.metrics) != 1:
            return _reject("AMBIGUOUS_OR_MISSING_INHERITED_METRIC", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
        resolved_metrics = inherited_context.metrics
    else:  # NONE
        if mentions.metrics:
            return _reject("OMITTED_EXPLICIT_METRIC", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
        if action == "ANSWER" and clarification is not None:
            resolved_metrics = clarification.confirmed_context.metrics

    # 9.2 时间槽位核验与解析（v3 单一非空枚举 period_action）。
    resolved_interval: SalesInterval | None = None
    if plan.period_action in PERIOD_VALUES:
        if mentions.periods != {plan.period_action} or mentions.vague_time:
            return _reject("UNGROUNDED_OR_CONFLICTING_PERIOD_USE", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
        if action == "ANSWER" and clarification is not None and "TIME_RANGE" not in clarification.missing_slots:
            return _reject("ANSWER_UNEXPECTED_TIME_RANGE", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
        try:
            resolved_interval = resolve_typed_period(plan.period_action, anchor=anchor, allow_custom_range=allow_custom_range)  # type: ignore[arg-type]
        except TemporalResolutionError:
            return _reject("INVALID_TIME_RESOLUTION", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
    elif plan.period_action == "INHERIT":
        if mentions.periods or mentions.vague_time or mentions.explicit_date:
            return _reject("INHERIT_PERIOD_CONFLICTS_WITH_EXPLICIT_TIME", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
        if inherited_context is None:
            return _reject("MISSING_INHERITED_PERIOD", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
        resolved_interval = inherited_context.interval
    else:  # NONE
        if mentions.periods:
            return _reject("OMITTED_EXPLICIT_PERIOD", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
        if action == "ANSWER" and clarification is not None:
            resolved_interval = clarification.confirmed_context.interval

    # 10. 构造最终确定性上下文并复核缺失槽位。
    confirmed = ConfirmedContext(metrics=resolved_metrics, interval=resolved_interval, basis="PAID_AT_GROSS")
    missing = _missing(confirmed)

    if action == "ANSWER":
        # 补答必须实际补齐槽位；仍缺槽位按无效补答拒绝。
        if missing:
            return _reject("INCOMPLETE_CLARIFY_ANSWER", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
        return TypedMergeResult(
            disposition="ACCEPT_SALES",
            reason="VERIFIED_CLARIFY_ANSWER",
            decision=TurnDecision(
                outcome="SALES",
                relation="CONTINUE",
                source_execution_id=None,
                context=confirmed,
                missing_slots=(),
            ),
            mentions=mentions,
            review_enforced=True,
            adapted_intent=adapted_intent,
            adapted_relation="CONTINUE",
        )

    if missing:
        # 必须具备有效业务指标（如缺时间）或明确纯否定清除后才走澄清；两槽全空按拒绝处理。
        if not resolved_metrics:
            return _reject("MISSING_METRIC_AND_TIME", mentions, action=action, adapted_intent=adapted_intent, adapted_relation=adapted_relation)
        return TypedMergeResult(
            disposition="CLARIFY",
            reason="CLARIFY_MISSING_" + "_".join(missing),
            decision=TurnDecision(
                outcome="CLARIFY",
                relation=adapted_relation,
                source_execution_id=eligible_source.execution_id if plan.relation == "FOLLOW_UP" and eligible_source else None,
                context=confirmed,
                missing_slots=missing,
            ),
            mentions=mentions,
            review_enforced=True,
            adapted_intent=adapted_intent,
            adapted_relation=adapted_relation,
        )

    source_id = eligible_source.execution_id if plan.relation == "FOLLOW_UP" and eligible_source is not None else None
    return TypedMergeResult(
        disposition="ACCEPT_SALES",
        reason="VERIFIED_TYPED_SALES",
        decision=TurnDecision(
            outcome="SALES",
            relation=adapted_relation,
            source_execution_id=source_id,
            context=confirmed,
            missing_slots=(),
        ),
        mentions=mentions,
        review_enforced=True,
        adapted_intent=adapted_intent,
        adapted_relation=adapted_relation,
    )


def merge_verified_turn(
    *,
    current: P01Context,
    turn: VerifiedTurn,
    plan: SalesPlan | None,
    review: TypedReviewDecision | None,
    allow_custom_range: bool = False,
) -> TypedMergeResult:
    """先执行既有 VerifiedTurn 投影摘要与绑定复核，再执行类型化确定性合并。"""
    turn.verify(current)
    eligible = turn.binding.eligible_source
    snapshot = turn.projection.snapshots[0] if eligible is not None else None
    inherited = snapshot.approved_context if snapshot is not None else None
    return merge_typed_plan(
        action=turn.binding.action,
        question=current.question,
        anchor=turn.binding.turn_time_anchor,
        plan=plan,
        review=review,
        allowed_actions=frozenset(current.allowed_actions),
        eligible_source=eligible,
        inherited_context=inherited,
        clarification=turn.clarification,
        allow_custom_range=allow_custom_range,
    )
