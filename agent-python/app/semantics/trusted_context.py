"""新轮次协议的有界投影与独立语义复核。模型输入不包含服务凭据或历史正文。"""

import hashlib
import json
import re
from collections.abc import Callable
from dataclasses import dataclass
from typing import Annotated, Literal, Self

from pydantic import Field, field_validator, model_validator

from app.schemas import J01Base, P01Context, P01Response, PositiveId, StrictModel, UtcTime
from app.semantics.decision import ApprovedMetric
from app.semantics.evidence import Evidence, locate_evidence
from app.semantics.grounding import metrics_agree, supported_source_spans, time_agrees, time_modifiers, utterance_issue
from app.semantics.intent import MetricMention, RecentFullDays, RelativeTime, StructuredIntent, TimeExpression
from app.semantics.intent_json import IntentDecodeError, _decode_object
from app.semantics.model_session import SemanticModelSession, SemanticStage, check_cancellation
from app.semantics.output_format import StructuredOutputMode
from app.semantics.request_grounding import task_context_issue, unsupported_condition
from app.semantics.segments import register_source
from app.semantics.temporal_resolver import SalesInterval, resolve, valid_turn_anchor

Relation = Literal["CONTINUE", "INDEPENDENT", "AMBIGUOUS"]
Slot = Literal["METRIC", "TIME_RANGE"]
Action = Literal["TURN", "NEW_TOPIC", "ANSWER", "ABANDON"]
Digest = Annotated[str, Field(pattern=r"^[a-f0-9]{64}$")]
Uuid = Annotated[str, Field(pattern=r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")]
_METRICS = frozenset({"GROSS_SALES_AMOUNT", "PAID_ORDER_COUNT"})
_CONTINUATION = re.compile(r"^(?:那(?:么)?|不对[，,]?|改(?:查|为|成|看)|按(?:刚才|之前|同样)的(?:口径|范围|区间))")
_GLUE = re.compile(
    r"(?:(?:请问|请|帮我|给我|麻烦|统计|查询|看看|看一下|查查|算算|查|看|的|是多少|有多少|多少|"
    r"有几笔|几笔|怎么样|多少笔|数|数量|一下|一共|合计|和|与|呢|吗|再|一次|上|同样|刚才)"
    r"|[\s，。！？；、,.!?])*"
)


class ConfirmedContext(StrictModel):
    metrics: Annotated[tuple[ApprovedMetric, ...], Field(max_length=2)]
    interval: SalesInterval | None
    basis: Literal["PAID_AT_GROSS"]

    @field_validator("metrics", mode="before")
    @classmethod
    def immutable_metrics(cls, value: object) -> object:
        return tuple(value) if isinstance(value, list) else value

    @field_validator("metrics")
    @classmethod
    def distinct_metrics(cls, value: tuple[ApprovedMetric, ...]) -> tuple[ApprovedMetric, ...]:
        if len(value) != len(set(value)):
            raise ValueError("Duplicate metric")
        return value


class SnapshotReference(StrictModel):
    execution_id: PositiveId
    user_message_id: PositiveId
    user_seq: PositiveId
    topic_root_execution_id: PositiveId
    schema_version: Literal[1]
    policy_version: Literal["paid-at-gross-v1"]
    digest: Digest


class SnapshotContext(StrictModel):
    metrics: tuple[ApprovedMetric]
    interval: SalesInterval
    basis: Literal["PAID_AT_GROSS"]

    @field_validator("metrics", mode="before")
    @classmethod
    def immutable_metrics(cls, value: object) -> object:
        return tuple(value) if isinstance(value, list) else value


class Snapshot(StrictModel):
    ref: SnapshotReference
    approved_context: SnapshotContext | None


class HistoryCursor(StrictModel):
    user_seq: PositiveId
    previous_execution_id: PositiveId | None
    eligible_source: SnapshotReference | None


class ClarificationRef(StrictModel):
    id: Uuid
    submitted_version: PositiveId
    claim_version: PositiveId | None


class CurrentTurnBinding(StrictModel):
    version: Literal["p11-context-v1"]
    action: Action
    user_message_id: PositiveId
    user_seq: PositiveId
    turn_time_anchor: UtcTime
    history_cursor: HistoryCursor
    clarification_ref: ClarificationRef | None

    @property
    def eligible_source(self) -> SnapshotReference | None:
        return self.history_cursor.eligible_source

    @model_validator(mode="after")
    def compatible_action(self) -> Self:
        ref = self.clarification_ref
        if self.history_cursor.user_seq != self.user_seq:
            raise ValueError("Invalid history cursor")
        if self.action == "ANSWER":
            if (ref is None or ref.claim_version is None
                    or int(ref.submitted_version) + 1 != int(ref.claim_version) or self.eligible_source is not None):
                raise ValueError("Invalid answer binding")
        elif self.action == "ABANDON":
            if ref is None or ref.claim_version is not None or self.eligible_source is not None:
                raise ValueError("Invalid abandon binding")
        elif ref is not None:
            raise ValueError("Unexpected clarification binding")
        if self.action == "NEW_TOPIC" and self.eligible_source is not None:
            raise ValueError("A new topic cannot inherit a snapshot")
        if self.eligible_source is not None and int(self.eligible_source.user_seq) >= int(self.user_seq):
            raise ValueError("Future source")
        return self


class ContextProjection(StrictModel):
    version: Literal["p11-context-v1"]
    history_cursor: HistoryCursor
    eligible_source: SnapshotReference | None
    snapshots: Annotated[tuple[Snapshot, ...], Field(max_length=4)]

    @field_validator("snapshots", mode="before")
    @classmethod
    def immutable_snapshots(cls, value: object) -> object:
        return tuple(value) if isinstance(value, list) else value


class ClarificationProjection(StrictModel):
    id: Uuid
    version: PositiveId
    origin_execution_id: PositiveId
    origin_user_message_id: PositiveId
    asked_by_execution_id: PositiveId
    clarification_message_id: PositiveId
    step_no: Literal[1, 2]
    claimed_by_execution_id: PositiveId
    missing_slots: Annotated[tuple[Slot, ...], Field(min_length=1, max_length=2)]
    confirmed_context: ConfirmedContext
    expires_at: UtcTime

    @field_validator("missing_slots", mode="before")
    @classmethod
    def immutable_slots(cls, value: object) -> object:
        return tuple(value) if isinstance(value, list) else value

    @model_validator(mode="after")
    def declared_missing_only(self) -> Self:
        if self.missing_slots != _missing(self.confirmed_context):
            raise ValueError("Unexpected clarification slots")
        return self


def _missing(context: ConfirmedContext) -> tuple[Slot, ...]:
    result: list[Slot] = []
    if not context.metrics:
        result.append("METRIC")
    if context.interval is None:
        result.append("TIME_RANGE")
    return tuple(result)


class VerifiedTurn(StrictModel):
    binding: CurrentTurnBinding
    projection: ContextProjection
    clarification: ClarificationProjection | None
    projection_digest: Digest

    def verify(self, current: P01Context) -> None:
        if (self.projection.history_cursor != self.binding.history_cursor
                or self.projection.eligible_source != self.binding.eligible_source):
            raise ValueError("Inconsistent history projection")
        refs = [item.ref for item in self.projection.snapshots]
        sequences = [int(ref.user_seq) for ref in refs]
        if (not self.binding.turn_time_anchor <= current.server_time < min(current.deadline_at, current.grant_expires_at)
                or len(set(sequences)) != len(sequences)
                or sequences != sorted(sequences, reverse=True)
                or any(seq >= int(self.binding.user_seq) for seq in sequences)
                or len({ref.execution_id for ref in refs}) != len(refs)
                or any(ref.execution_id == current.execution_id for ref in refs)):
            raise ValueError("Invalid current execution projection")
        usable = [item.ref for item in self.projection.snapshots if item.approved_context is not None]
        if usable != ([] if self.binding.eligible_source is None else [self.binding.eligible_source]):
            raise ValueError("Unexpected inherited source")
        if usable and self.projection.snapshots[0].ref != usable[0]:
            raise ValueError("Cannot bypass a newer invalid source")
        goal = self.clarification
        if self.binding.action == "ANSWER":
            ref = self.binding.clarification_ref
            if (goal is None or ref is None or goal.id != ref.id or goal.version != ref.claim_version
                    or goal.claimed_by_execution_id != current.execution_id or goal.expires_at <= self.binding.turn_time_anchor):
                raise ValueError("Clarification is not bound to the current answer")
        elif goal is not None:
            raise ValueError("Unexpected clarification")

        if self.projection_digest != projection_fingerprint(current, self.binding, self.projection, goal):
            raise ValueError("Projection digest mismatch")


class ContextJ01Request(J01Base):
    context_binding: CurrentTurnBinding


class ContextP01Context(P01Context):
    context_bound = True
    context_binding: CurrentTurnBinding
    context_projection: ContextProjection
    clarification_projection: ClarificationProjection | None
    projection_digest: Digest

    def verified_turn(self) -> VerifiedTurn:
        result = VerifiedTurn(binding=self.context_binding, projection=self.context_projection,
                              clarification=self.clarification_projection, projection_digest=self.projection_digest)
        result.verify(self)
        return result


class ContextP01Response(P01Response):
    data: ContextP01Context


def _canonical(model: StrictModel | None) -> str | None:
    if model is None:
        return None
    return json.dumps(model.model_dump(mode="json"), ensure_ascii=False, separators=(",", ":"), sort_keys=True)


def projection_fingerprint(
    current: P01Context, binding: CurrentTurnBinding, projection: ContextProjection, clarification: ClarificationProjection | None,
) -> str:
    digest = hashlib.sha256()
    question_digest = hashlib.sha256(current.question.encode("utf-8")).hexdigest()
    for field in ("shoppilot.p11-context-v1", current.requestId, current.execution_id, current.conversation_id,
                  current.merchant_id, current.user_id, question_digest, _canonical(binding), _canonical(projection),
                  _canonical(clarification)):
        value = field.encode("utf-8") if field is not None else b""
        digest.update((len(value) if field is not None else -1).to_bytes(4, "big", signed=True))
        digest.update(value)
    return digest.hexdigest()


class Candidate(StrictModel):
    intent: Literal["BUSINESS_ANALYTICS", "GENERAL_CHAT", "KNOWLEDGE_QA", "UNSUPPORTED"]
    relation: Relation
    relation_evidence: Evidence | None
    source_execution_id: PositiveId | None
    metrics: Annotated[tuple[MetricMention, ...], Field(max_length=2)]
    time: TimeExpression | None
    has_other_conditions: bool
    metric_op: Literal["KEEP", "REPLACE", "CLEAR"] | None = None
    time_op: Literal["KEEP", "REPLACE", "CLEAR"] | None = None
    negated_time: Evidence | None = None

    @field_validator("metrics", mode="before")
    @classmethod
    def immutable_metrics(cls, value: object) -> object:
        return tuple(value) if isinstance(value, list) else value


class TurnDecision(StrictModel):
    outcome: Literal["SALES", "CLARIFY", "INVALID_ANSWER", "INDEPENDENT", "REJECT"]
    relation: Relation
    source_execution_id: PositiveId | None = None
    context: ConfirmedContext | None = None
    missing_slots: tuple[Slot, ...] = ()


class SalesEvidence(SalesInterval):
    version: Literal["p11-sales-evidence-v1"]
    projection_digest: Digest
    relation: Literal["INDEPENDENT", "CONTINUE"]
    source_execution_id: PositiveId | None
    metric: ApprovedMetric
    time_zone: Literal["Asia/Shanghai"]

    @model_validator(mode="after")
    def relation_matches_source(self) -> Self:
        if (self.relation == "CONTINUE") != (self.source_execution_id is not None):
            raise ValueError("Inconsistent sales evidence source")
        return self


def _candidate(raw: str, current: P01Context, turn: VerifiedTurn) -> Candidate:
    try:
        result = Candidate.model_validate(_decode_object(raw))
        for evidence in (result.relation_evidence, result.negated_time, *(metric.evidence for metric in result.metrics),
                         result.time.evidence if result.time else None):
            if evidence is not None:
                locate_evidence(current.question, evidence)
        if result.source_execution_id is not None and (
            result.relation != "CONTINUE" or turn.binding.eligible_source is None
            or result.source_execution_id != turn.binding.eligible_source.execution_id
        ):
            raise ValueError("Unregistered inherited source")
        return result
    except ValueError:
        raise IntentDecodeError("Invalid trusted context candidate") from None


def _shape(candidate: Candidate) -> object:
    return (candidate.intent, candidate.relation, candidate.source_execution_id,
            frozenset(item.metric for item in candidate.metrics),
            candidate.time.model_dump(exclude={"evidence"}) if candidate.time else None, candidate.has_other_conditions,
            candidate.metric_op, candidate.time_op, candidate.negated_time is not None)


def _explicit_fields(candidate: Candidate, question: str, anchor: str) -> tuple[tuple[ApprovedMetric, ...], SalesInterval | None]:
    normalized = unicase_question(question)
    if candidate.has_other_conditions or task_context_issue(normalized) or unsupported_condition(normalized):
        raise ValueError("Unsupported original condition")
    markers = supported_source_spans(question, greeting=False)
    metric_markers = tuple(span for role, span in markers if role == "METRIC")
    temporal_markers = tuple(span for role, span in markers if role == "TIME")
    if bool(metric_markers) != bool(candidate.metrics) or bool(temporal_markers) != bool(candidate.time):
        raise ValueError("Unexplained explicit field")
    metrics = tuple(dict.fromkeys(metric.metric for metric in candidate.metrics))
    if len(metrics) != len(candidate.metrics) or not set(metrics) <= _METRICS:
        raise ValueError("Unsupported metric")
    if not metrics and re.search(r"订单|单量|订单数", normalized):
        raise ValueError("Ambiguous order metric")
    if metrics:
        assert candidate.metrics
        projected = StructuredIntent(
            schema_version=1, intent_type="SALES_ANALYSIS", requested_metrics=candidate.metrics,
            time_expression=candidate.time, constraints=(), clarification=None, intent_evidence=(candidate.metrics[0].evidence,),
        )
        if not metrics_agree(question, projected) or utterance_issue(question, greeting=False, metrics=frozenset(metrics)):
            raise ValueError("Metric evidence does not agree")
    interval = None
    modifiers = time_modifiers(question)
    if candidate.time:
        if not time_agrees(question, candidate.time, strict_day_count=True):
            raise ValueError("Time evidence does not agree")
        interval = resolve(candidate.time, server_time=anchor)
        if any(role == "CURRENT_END" for role, _ in modifiers) and interval.end_time != anchor:
            raise ValueError("Time endpoint does not agree")
    elif modifiers:
        raise ValueError("Unexplained time modifier")
    masked = list(question)
    for span in (*metric_markers, *temporal_markers, *(span for _, span in modifiers)):
        masked[span.start:span.end] = " " * (span.end - span.start)
    remainder = _CONTINUATION.sub("", unicase_question("".join(masked)), count=1)
    if not _GLUE.fullmatch(remainder):
        raise ValueError("Unexplained source text")
    checked: tuple[ApprovedMetric, ...] = tuple(
        metric for metric in metrics if metric in ("GROSS_SALES_AMOUNT", "PAID_ORDER_COUNT")
    )
    return checked, interval


def unicase_question(question: str) -> str:
    # 仅对容错语法和否定保护归一化，证据的码点坐标始终使用原文。
    import unicodedata

    return unicodedata.normalize("NFKC", question).strip()


_DAY = r"昨天|昨日|前天|前日|上个月|上月|最近七天|最近7天|最近七个完整自然日"
_METRIC = r"销售额|销售金额|支付订单数|已支付订单数"
_FIRST = re.compile(rf"(?:请|帮我|给我|统计|查询|查|看|一下)*({_DAY})(?:的)?({_METRIC})(?:是?多少|有多少|呢|吗)?")
_FOLLOW = re.compile(rf"(那(?:么)?)({_DAY})(?:呢|的呢|怎么样)?")
_TIME_CHANGE = re.compile(rf"(不查(上周|昨天|前天|上个月)),查({_DAY})")
_TIME_CLEAR = re.compile(r"(不查(上周|昨天|前天|上个月))")
_METRIC_CHANGE = re.compile(rf"((?:不对,|那|改查|只查)(?:只查)?)({_METRIC})(?:呢|是多少)?")
_REPEAT = {"按刚才的口径再查一次", "按刚才的范围再查一次", "按同样的口径再查一次"}
_RELATIVE = {"昨天": "YESTERDAY", "昨日": "YESTERDAY", "前天": "DAY_BEFORE_YESTERDAY",
             "前日": "DAY_BEFORE_YESTERDAY", "上个月": "LAST_MONTH", "上月": "LAST_MONTH", "上周": "LAST_WEEK"}


def _compact(text: str) -> str:
    return re.sub(r"\s+", "", unicase_question(text)).rstrip("。.!?")


@dataclass(frozen=True)
class _Terms:
    prefix: str = ""
    metric: str | None = None
    time: str | None = None
    negated_time: str | None = None


def _turn_terms(question: str) -> _Terms | None:
    # 只开放 Stage 1 Java 能按原文独立核验的经营路径。
    text = _compact(question)
    if len(question.encode("utf-16-le")) > 512:
        return None
    if match := _FIRST.fullmatch(text):
        return _Terms(metric=match[2], time=match[1])
    if match := _FOLLOW.fullmatch(text):
        return _Terms(prefix=match[1], time=match[2])
    if match := _TIME_CHANGE.fullmatch(text):
        return _Terms(prefix=match[1], time=match[3], negated_time=match[2])
    if match := _TIME_CLEAR.fullmatch(text):
        return _Terms(prefix=match[1], negated_time=match[2])
    if match := _METRIC_CHANGE.fullmatch(text):
        return _Terms(prefix=match[1], metric=match[2])
    if text in _REPEAT:
        return _Terms(prefix=text)
    return None


def _ground_sales(candidate: Candidate, question: str, terms: _Terms, source: SnapshotReference | None,
                  anchor: str) -> tuple[ApprovedMetric | None, SalesInterval | None]:
    relation = "CONTINUE" if terms.prefix else "INDEPENDENT"
    if (candidate.has_other_conditions or candidate.intent != "BUSINESS_ANALYTICS" or candidate.relation != relation
            or candidate.source_execution_id != (source.execution_id if source is not None and terms.prefix else None)):
        raise ValueError("Unsupported sales relationship")
    if terms.prefix:
        if source is None or candidate.relation_evidence is None:
            raise ValueError("Continuation requires the registered source and current evidence")
        span = locate_evidence(question, candidate.relation_evidence)
        if _compact(question[:span.start]) or not _compact(question[span.start:span.end]).startswith(terms.prefix):
            raise ValueError("Invalid continuation evidence")
    elif candidate.relation_evidence is not None:
        raise ValueError("Independent sales cannot inherit")
    expected_metric = "REPLACE" if terms.metric is not None else "KEEP"
    expected_time = "REPLACE" if terms.time is not None else "CLEAR" if terms.negated_time else "KEEP"
    if (candidate.metric_op, candidate.time_op) != (expected_metric, expected_time):
        raise ValueError("Unverified merge operations")
    metric: ApprovedMetric | None = None
    if terms.metric is not None:
        metric = "PAID_ORDER_COUNT" if "订单" in terms.metric else "GROSS_SALES_AMOUNT"
        if (len(candidate.metrics) != 1 or candidate.metrics[0].metric != metric
                or _compact(candidate.metrics[0].evidence.quote) != terms.metric):
            raise ValueError("Unverified replacement metric")
    elif candidate.metrics:
        raise ValueError("Unexpected metric replacement")
    negated_span = None
    if terms.negated_time:
        if candidate.negated_time is None or _compact(candidate.negated_time.quote) != terms.negated_time:
            raise ValueError("Unverified negated interval")
        negated_span = locate_evidence(question, candidate.negated_time)
        if _compact(question[:negated_span.start]) != "不查":
            raise ValueError("Invalid negated interval position")
    elif candidate.negated_time is not None:
        raise ValueError("Unexpected negation")
    if terms.time is None:
        if candidate.time is not None:
            raise ValueError("Unexpected time replacement")
        return metric, None
    expression = candidate.time
    expected_kind = _RELATIVE.get(terms.time)
    kind_matches = (isinstance(expression, RelativeTime) and expression.kind == expected_kind if expected_kind else
                    isinstance(expression, RecentFullDays) and expression.days == 7)
    if expression is None or _compact(expression.evidence.quote) != terms.time or not kind_matches:
        raise ValueError("Unverified replacement interval")
    if negated_span is not None and (locate_evidence(question, expression.evidence).start < negated_span.end
                                     or _RELATIVE.get(terms.negated_time or "") == expected_kind):
        raise ValueError("Contradictory interval")
    return metric, resolve(expression, server_time=anchor)


def _merge_sales(terms: _Terms, fields: tuple[ApprovedMetric | None, SalesInterval | None],
                 inherited: SnapshotContext | None) -> ConfirmedContext:
    metric, interval = fields
    metrics = (metric,) if metric is not None else inherited.metrics if inherited is not None else ()
    # 无替换且无否定时才继承旧的完整区间。清除后保留空值，由派发前检查阻断。
    if terms.time is None and terms.negated_time is None and inherited is not None:
        interval = inherited.interval
    return ConfirmedContext(metrics=metrics, interval=interval, basis="PAID_AT_GROSS")


_STAGE_PROMPT = (
    "JSON intent,relation,relation_evidence,source_execution_id,metrics,time,has_other_conditions,metric_op,time_op,negated_time."
    " BUSINESS_ANALYTICS INDEPENDENT/CONTINUE KEEP/REPLACE/CLEAR. Data."
    " Return one JSON object with evidence from this turn."
    " {quote,occurrence:null}. metrics:[{metric,evidence}] GROSS_SALES_AMOUNT/PAID_ORDER_COUNT."
    " time:{kind,evidence,days?} YESTERDAY/DAY_BEFORE_YESTERDAY/LAST_MONTH/RECENT_FULL_DAYS."
)


def _json(value: object) -> str:
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), sort_keys=True)


def _input_upper_bound(messages: str) -> int:
    # 暂无本地千问 tokenizer。用完整消息 UTF-8 字节加封装预留做保守预检，并核对服务端 usage。
    return sum(len(message["role"].encode("utf-8")) + len(message["content"].encode("utf-8"))
               for message in json.loads(messages)) + 32


async def evaluate_turn(
    current: P01Context, turn: VerifiedTurn, session: SemanticModelSession, *,
    count_input_tokens: Callable[[str], int] = _input_upper_bound, max_projection_bytes: int = 8192, max_input_tokens: int = 1024,
) -> TurnDecision:
    """仅形成候选决定。Java 起送许可和 Finish 必须独立核验。"""
    turn.verify(current)
    denied = TurnDecision(outcome="REJECT", relation="AMBIGUOUS")
    if turn.binding.action == "ABANDON" or not 0 < max_projection_bytes <= 8192 or not 0 < max_input_tokens <= 1024:
        return denied
    if len(_json(turn.model_dump(mode="json")).encode("utf-8")) > max_projection_bytes:
        return denied
    source = register_source(current.question)
    if not source.quotes_balanced or not 1 <= len(source.segments) <= 32 or len(current.question.encode("utf-8")) > 8192:
        return denied

    terms = _turn_terms(current.question) if turn.binding.action == "TURN" else None
    eligible = turn.binding.eligible_source
    snapshot = turn.projection.snapshots[0] if eligible is not None else None
    goal = turn.clarification
    # 只封装一份已核验的可继承快照，不复制 cursor 或历史正文。两阶段复用同一份输入。
    model_projection = {
        "anchor": turn.binding.turn_time_anchor,
        "source": None if snapshot is None else snapshot.model_dump(mode="json"),
    }
    if goal is not None:
        model_projection["answer"] = {"missing": goal.missing_slots, "confirmed": goal.confirmed_context.model_dump(mode="json")}
    user_prompt = _json({"question": current.question, "trusted": model_projection})

    async def read(stage: SemanticStage) -> Candidate:
        check_cancellation()
        await session.checkpoint()
        messages = [{"role": "system", "content": f"{stage} {_STAGE_PROMPT}"}, {"role": "user", "content": user_prompt}]
        tokens = count_input_tokens(_json(messages))
        if type(tokens) is not int or not 0 <= tokens <= max_input_tokens:
            raise IntentDecodeError("Context input exceeds token budget")
        response = await session.complete(stage, messages, mode=StructuredOutputMode.JSON_OBJECT)
        await session.checkpoint()
        actual = response.usage.prompt_tokens
        if actual is not None and (type(actual) is not int or not 0 <= actual <= max_input_tokens):
            raise IntentDecodeError("Provider input exceeds token budget")
        if terms is not None and actual is None:
            raise IntentDecodeError("Missing input token evidence")
        if response.finish_reason != "stop" or response.tool_calls:
            raise IntentDecodeError("Context stage returned an invalid completion")
        return _candidate(response.text, current, turn)

    try:
        first, second = await read("INTERPRET"), await read("REVIEW")
    except IntentDecodeError:
        return denied
    if _shape(first) != _shape(second):
        return denied
    if terms is not None:
        anchor = turn.binding.turn_time_anchor
        if not valid_turn_anchor(anchor) or "sales.read" not in current.allowed_actions:
            return denied
        try:
            grounded = _ground_sales(first, current.question, terms, eligible, anchor)
            if grounded != _ground_sales(second, current.question, terms, eligible, anchor):
                return denied
        except ValueError:
            return denied
        combined = _merge_sales(terms, grounded, snapshot.approved_context if terms.prefix and snapshot else None)
        if _missing(combined) or len(_json(combined.model_dump(mode="json")).encode("utf-8")) > max_projection_bytes:
            return denied
        return TurnDecision(outcome="SALES", relation=first.relation, source_execution_id=first.source_execution_id, context=combined)
    answer = goal
    if answer is not None and first.relation != "CONTINUE":
        return TurnDecision(outcome="INVALID_ANSWER", relation="CONTINUE")
    if first.intent == "UNSUPPORTED" and answer is not None:
        return TurnDecision(outcome="INVALID_ANSWER", relation=first.relation)
    if first.intent in ("GENERAL_CHAT", "KNOWLEDGE_QA"):
        return TurnDecision(outcome="INDEPENDENT", relation="INDEPENDENT") if (
            first.relation == "INDEPENDENT" and answer is None
        ) else denied
    if first.intent != "BUSINESS_ANALYTICS" or "sales.read" not in current.allowed_actions:
        return denied

    # 原有澄清契约只接受独立缺时间和已认领补答。历史合并只发生在上面的普通 TURN 路径。
    if first.source_execution_id is not None or (answer is None and first.relation != "INDEPENDENT"):
        return denied

    try:
        explicit = _explicit_fields(first, current.question, turn.binding.turn_time_anchor)
        if explicit != _explicit_fields(second, current.question, turn.binding.turn_time_anchor):
            return denied
    except ValueError:
        return TurnDecision(outcome="INVALID_ANSWER", relation=first.relation) if answer is not None else denied
    metrics, interval = explicit
    inherited = None
    if answer is not None:
        inherited = answer.confirmed_context
        if (metrics and "METRIC" not in answer.missing_slots) or (interval is not None and "TIME_RANGE" not in answer.missing_slots):
            return TurnDecision(outcome="INVALID_ANSWER", relation=first.relation)
        if not metrics and interval is None:
            return TurnDecision(outcome="INVALID_ANSWER", relation=first.relation)
    combined = ConfirmedContext(metrics=metrics or (inherited.metrics if inherited else ()),
                                interval=interval or (inherited.interval if inherited else None), basis="PAID_AT_GROSS")
    missing = _missing(combined)
    check_cancellation()
    await session.checkpoint()
    if len(_json(combined.model_dump(mode="json")).encode("utf-8")) > max_projection_bytes or (answer is None and not missing):
        return denied
    return TurnDecision(outcome="CLARIFY" if missing else "SALES", relation=first.relation,
                        context=combined, missing_slots=missing)
