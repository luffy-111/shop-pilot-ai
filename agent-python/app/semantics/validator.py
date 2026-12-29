"""核对两份不可信候选，并在执行预算内返回应用决定。"""

import re
import unicodedata
from collections.abc import Callable
from typing import cast

from app.clients.qwen_provider import ProviderError, ProviderErrorCode
from app.schemas import KNOWLEDGE_ACTION, P01Context
from app.semantics.coverage import standalone_politeness, unresolved_segments
from app.semantics.decision import (
    ApprovedGreeting, ApprovedKnowledge, ApprovedMetric, ApprovedSales, ExecutionBinding, RejectedIntent,
    RejectionKind, SemanticDecision,
)
from app.semantics.evidence import EvidenceSpan, locate_evidence
from app.semantics.grounding import metrics_agree, supported_source_spans, time_agrees, time_modifiers, utterance_issue
from app.semantics.intent import StructuredIntent
from app.semantics.intent_json import IntentDecodeError, decode_intent_json
from app.semantics.intent_projection import legacy_projection
from app.semantics.intent_v2 import StructuredIntentV2, StructuredIntentV3, Version
from app.semantics.interpreter import SemanticInterpreter, extract_intent_v3
from app.semantics.model_session import ModelCallBudgetExhausted, SemanticModelSession, check_cancellation
from app.semantics.output_format import StructuredOutputMode
from app.semantics.request_grounding import conflicts_with_knowledge
from app.semantics.reviewer import SemanticReviewer
from app.semantics.segments import RegisteredSource, register_source
from app.semantics.temporal_resolver import TemporalResolutionError, resolve

_SALES_METRICS = frozenset({"GROSS_SALES_AMOUNT", "PAID_ORDER_COUNT"})
_CONDITION_PREFIX = re.compile(r"^(?:(?:仅|只)(?:统计|查|算|含|看)|限定为|限制为|排除|不包括|不包含|包含|包括|仅限)\s*")
_EDGES = " \t\r\n，。！？、：；,.!?:;"


def _recheck(candidate: StructuredIntent, question: str) -> StructuredIntent:
    # 直接构造、model_copy 等输入也需经过严格入口，不能跳过结构和原文证据核对。
    try:
        raw = candidate.model_dump_json(warnings="error")
    except ValueError:
        raise IntentDecodeError("Invalid semantic candidate object") from None
    return decode_intent_json(raw, question=question)


def _metrics(candidate: StructuredIntent) -> frozenset[str]:
    return frozenset(item.metric for item in candidate.requested_metrics)


def _conditions(
    question: str, candidate: StructuredIntent,
) -> list[tuple[str, str, str, EvidenceSpan]]:
    conditions = []
    for item in candidate.constraints:
        target = _CONDITION_PREFIX.sub("", item.evidence.quote.strip(_EDGES), count=1).strip(_EDGES)
        conditions.append((item.kind, item.polarity, target, locate_evidence(question, item.evidence)))
    return sorted(conditions, key=lambda value: (*value[:3], value[3].start))


def _shape_conflict(question: str, candidate: StructuredIntent) -> bool:
    if len(_metrics(candidate)) != len(candidate.requested_metrics):
        return True
    conditions = _conditions(question, candidate)
    targets = {(kind, target) for kind, _, target, _ in conditions}
    if len(targets) != len(conditions) or any(not target for _, _, target, _ in conditions):
        return True
    for item in candidate.constraints:
        quote = item.evidence.quote.strip(_EDGES)
        if (item.polarity == "INCLUDE" and quote.startswith(("排除", "不包括", "不包含"))
                or item.polarity == "EXCLUDE" and quote.startswith(("只统计", "仅限", "包含", "包括"))):
            return True
    return False


def candidates_agree(question: str, first: StructuredIntent, second: StructuredIntent) -> bool:
    """比较复核结论，只报告一致性，不批准执行。"""
    if first.intent_type != second.intent_type or _metrics(first) != _metrics(second):
        return False
    left, right = first.time_expression, second.time_expression
    if (left is None) != (right is None):
        return False
    if left and right and left.model_dump(exclude={"evidence"}) != right.model_dump(exclude={"evidence"}):
        return False
    reason1 = first.clarification.reason if first.clarification else None
    reason2 = second.clarification.reason if second.clarification else None
    if reason1 != reason2 or len(first.constraints) != len(second.constraints):
        return False
    for a, b in zip(_conditions(question, first), _conditions(question, second), strict=True):
        if a[:3] != b[:3] or max(a[3].start, b[3].start) >= min(a[3].end, b[3].end):
            return False
    return True


def _intent_rejection(candidate: StructuredIntent) -> RejectedIntent | None:
    if candidate.clarification:
        return RejectedIntent(RejectionKind.CLARIFICATION_REQUIRED, candidate.clarification.reason)
    if candidate.intent_type in ("BUSINESS_UNSUPPORTED", "NON_BUSINESS"):
        return RejectedIntent(RejectionKind.UNSUPPORTED, candidate.intent_type)
    if candidate.intent_type == "SALES_ANALYSIS":
        metrics = _metrics(candidate)
        if not metrics or "ORDER_COUNT_UNSPECIFIED" in metrics:
            return RejectedIntent(RejectionKind.CLARIFICATION_REQUIRED, "MISSING_OR_AMBIGUOUS_METRIC")
        if not metrics <= _SALES_METRICS or candidate.constraints:
            return RejectedIntent(RejectionKind.UNSUPPORTED, "UNSUPPORTED_METRIC_OR_CONDITION")
        if candidate.time_expression is None or candidate.time_expression.kind == "UNRESOLVED":
            return RejectedIntent(RejectionKind.CLARIFICATION_REQUIRED, "MISSING_OR_UNRESOLVED_TIME")
    return None


async def _checkpoint(session: SemanticModelSession) -> None:
    check_cancellation()
    await session.checkpoint()
    check_cancellation()


class SemanticValidator:
    def __init__(self, mode: StructuredOutputMode = StructuredOutputMode.JSON_SCHEMA, *, version: Version = 1) -> None:
        if type(version) is not int or version not in (1, 2, 3):
            raise ValueError("Invalid semantic version")
        self._version: Version = version
        self._mode: StructuredOutputMode = mode
        self._interpreter: SemanticInterpreter = SemanticInterpreter(mode)
        self._reviewer: SemanticReviewer = SemanticReviewer(mode)

    async def evaluate(
        self, context: P01Context, binding: ExecutionBinding, session: SemanticModelSession,
    ) -> SemanticDecision:
        """绑定来自原执行，context 必须由调用方完成 P01 核验。"""
        if not binding.matches(context):
            return RejectedIntent(RejectionKind.SCOPE_DENIED, "EXECUTION_BINDING_MISMATCH")
        if context.server_time >= min(context.deadline_at, context.grant_expires_at):
            return RejectedIntent(RejectionKind.TIMEOUT, "CONTEXT_EXPIRED")
        try:
            if self._version in (2, 3):
                return await self._evaluate_v2(context, binding, session)
            return await self._evaluate(context, binding, session)
        except IntentDecodeError:
            return RejectedIntent(RejectionKind.INVALID_MODEL_OUTPUT, "INVALID_STRUCTURED_INTENT")
        except TimeoutError:
            return RejectedIntent(RejectionKind.TIMEOUT, "EXECUTION_BUDGET_ELAPSED")
        except ModelCallBudgetExhausted:
            return RejectedIntent(RejectionKind.MODEL_FAILURE, "MODEL_CALL_BUDGET_EXHAUSTED")
        except ProviderError as failure:
            if failure.code is ProviderErrorCode.TIMEOUT:
                return RejectedIntent(RejectionKind.TIMEOUT, "MODEL_TIMEOUT")
            if failure.code in (ProviderErrorCode.PROTOCOL, ProviderErrorCode.INCOMPLETE):
                return RejectedIntent(RejectionKind.INVALID_MODEL_OUTPUT, failure.code.name)
            return RejectedIntent(RejectionKind.MODEL_FAILURE, failure.code.name)

    async def _evaluate(
        self, context: P01Context, binding: ExecutionBinding, session: SemanticModelSession,
    ) -> SemanticDecision:
        question = context.question
        await _checkpoint(session)
        first = _recheck(await self._interpreter.interpret(question, session), question)
        if _shape_conflict(question, first):
            return RejectedIntent(RejectionKind.SEMANTIC_CONFLICT, "CONFLICTING_CANDIDATE_FIELDS")
        if rejection := _intent_rejection(first):
            return rejection
        if first.intent_type == "SALES_ANALYSIS" and "sales.read" not in context.allowed_actions:
            return RejectedIntent(RejectionKind.SCOPE_DENIED, "SALES_READ_REQUIRED")
        await _checkpoint(session)
        second = _recheck(await self._reviewer.review(question, session), question)
        if _shape_conflict(question, second) or not candidates_agree(question, first, second):
            return RejectedIntent(RejectionKind.SEMANTIC_CONFLICT, "INDEPENDENT_REVIEW_DISAGREEMENT")

        return await self._approve(context, binding, session, first, second)

    async def _evaluate_v2(
        self, context: P01Context, binding: ExecutionBinding, session: SemanticModelSession,
    ) -> SemanticDecision:
        if len(context.question.encode("utf-8")) > 8192:
            return RejectedIntent(RejectionKind.CLARIFICATION_REQUIRED, "SOURCE_TOO_COMPLEX")
        source = register_source(context.question)
        if not 0 < len(source.segments) <= 32:
            return RejectedIntent(RejectionKind.CLARIFICATION_REQUIRED, "SOURCE_TOO_COMPLEX")
        if not source.quotes_balanced:
            return RejectedIntent(RejectionKind.CLARIFICATION_REQUIRED, "UNBALANCED_SOURCE_QUOTATION")
        await _checkpoint(session)
        if self._version == 3:
            candidate = await extract_intent_v3(source, session, "INTERPRET", self._mode)
            kinds = tuple(item.kind for item in candidate.objectives)
            if len(kinds) != 1:
                return RejectedIntent(RejectionKind.UNSUPPORTED, "MIXED_INTENT", kinds)
            if candidate.primary.kind == "CLARIFICATION":
                return RejectedIntent(RejectionKind.CLARIFICATION_REQUIRED, "UNIFIED_CLARIFICATION")
            if candidate.primary.kind == "UNSUPPORTED":
                return RejectedIntent(RejectionKind.UNSUPPORTED, "UNSUPPORTED")
            if candidate.primary.kind == "KNOWLEDGE_QA":
                return await self._approve_knowledge(context, binding, session, source, candidate)
            first_v2 = _unified_projection(candidate)
        else:
            candidate = None
            first_v2 = await self._interpreter.interpret_v2(source, session)
        if rejection := _unsupported_v2_obligation(first_v2):
            return rejection
        first = _project_v2(first_v2, source)
        if _shape_conflict(context.question, first):
            return RejectedIntent(RejectionKind.SEMANTIC_CONFLICT, "CONFLICTING_CANDIDATE_FIELDS")
        if rejection := _intent_rejection(first):
            return rejection
        if first.intent_type == "SALES_ANALYSIS" and "sales.read" not in context.allowed_actions:
            return RejectedIntent(RejectionKind.SCOPE_DENIED, "SALES_READ_REQUIRED")
        await _checkpoint(session)
        if candidate is None:
            second_v2 = await self._reviewer.review_v2(source, session)
        else:
            reviewed = await extract_intent_v3(source, session, "REVIEW", self._mode)
            if len(reviewed.objectives) != 1 or reviewed.primary.kind != candidate.primary.kind:
                return RejectedIntent(RejectionKind.SEMANTIC_CONFLICT, "INDEPENDENT_REVIEW_DISAGREEMENT")
            second_v2 = _unified_projection(reviewed)
        if _unsupported_v2_obligation(second_v2):
            return RejectedIntent(RejectionKind.SEMANTIC_CONFLICT, "INDEPENDENT_REVIEW_DISAGREEMENT")
        second = _project_v2(second_v2, source)
        if (_intent_rejection(second) or _shape_conflict(context.question, second)
                or not candidates_agree(context.question, first, second)):
            return RejectedIntent(RejectionKind.SEMANTIC_CONFLICT, "INDEPENDENT_REVIEW_DISAGREEMENT")
        def residual(spans: tuple[EvidenceSpan, ...]) -> bool:
            return any(unresolved_segments(source, candidate, grounded_modifiers=spans, unified=self._version == 3)
                       for candidate in (first_v2, second_v2))
        return await self._approve(context, binding, session, first, second, residual=residual)

    async def _approve_knowledge(
        self, context: P01Context, binding: ExecutionBinding, session: SemanticModelSession,
        source: RegisteredSource, first: StructuredIntentV3,
    ) -> SemanticDecision:
        if KNOWLEDGE_ACTION not in context.allowed_actions:
            return RejectedIntent(RejectionKind.SCOPE_DENIED, "KNOWLEDGE_GRANT_REQUIRED")
        # 只批准一个完整问题。程序分段和经营证据不能被模型标为礼貌或丢弃。
        query = context.question
        if (not 1 <= len(query) <= 800 or query != query.strip()
                or any(ord(char) < 32 or ord(char) == 127 for char in query)
                or supported_source_spans(unicodedata.normalize("NFKC", query), greeting=False)
                or conflicts_with_knowledge(unicodedata.normalize("NFKC", query))
                or not _complete_knowledge(first, source)):
            return RejectedIntent(RejectionKind.SEMANTIC_CONFLICT, "UNVERIFIED_KNOWLEDGE_QUESTION")
        await _checkpoint(session)
        second = await extract_intent_v3(source, session, "REVIEW", self._mode)
        if not _complete_knowledge(second, source):
            return RejectedIntent(RejectionKind.SEMANTIC_CONFLICT, "INDEPENDENT_REVIEW_DISAGREEMENT")
        await _checkpoint(session)
        return ApprovedKnowledge(binding, query)

    async def _approve(
        self, context: P01Context, binding: ExecutionBinding, session: SemanticModelSession,
        first: StructuredIntent, second: StructuredIntent,
        *, residual: Callable[[tuple[EvidenceSpan, ...]], bool] | None = None,
    ) -> SemanticDecision:
        question = context.question
        greeting = first.intent_type == "GREETING"
        metrics = _metrics(first)
        modifiers = time_modifiers(question)
        if residual is not None and (not modifiers or greeting) and residual(()):
            return RejectedIntent(RejectionKind.SEMANTIC_CONFLICT, "UNRESOLVED_SOURCE_SEGMENTS")
        if issue := utterance_issue(question, greeting=greeting, metrics=metrics):
            return RejectedIntent(RejectionKind.SEMANTIC_CONFLICT, issue)
        await _checkpoint(session)
        if greeting:
            return ApprovedGreeting(binding)

        if not metrics_agree(question, first) or not metrics_agree(question, second):
            return RejectedIntent(RejectionKind.SEMANTIC_CONFLICT, "METRIC_EVIDENCE_CONFLICT")
        assert first.time_expression is not None and second.time_expression is not None
        if not all(time_agrees(question, expression, strict_day_count=self._version == 3)
                   for expression in (first.time_expression, second.time_expression)):
            return RejectedIntent(RejectionKind.SEMANTIC_CONFLICT, "TIME_EVIDENCE_CONFLICT")
        try:
            interval = resolve(first.time_expression, server_time=context.server_time)
        except TemporalResolutionError:
            return RejectedIntent(RejectionKind.CLARIFICATION_REQUIRED, "INVALID_SALES_INTERVAL")
        if any(role == "CURRENT_END" for role, _ in modifiers) and interval.end_time != context.server_time:
            return RejectedIntent(RejectionKind.SEMANTIC_CONFLICT, "TIME_EVIDENCE_CONFLICT")
        # 修饰语通过双候选日期接地及实际区间核验后，覆盖层才可以消耗它的原文。
        if residual is not None and modifiers and residual(tuple(span for _, span in modifiers)):
            return RejectedIntent(RejectionKind.SEMANTIC_CONFLICT, "UNRESOLVED_SOURCE_SEGMENTS")
        await _checkpoint(session)
        return ApprovedSales(binding, cast(frozenset[ApprovedMetric], metrics), interval)


def _project_v2(candidate: StructuredIntentV2, source: RegisteredSource) -> StructuredIntent:
    try:
        return legacy_projection(candidate, source)
    except ValueError:
        raise IntentDecodeError("Invalid v2 intent projection") from None


def _unified_projection(candidate: StructuredIntentV3) -> StructuredIntentV2:
    raw = candidate.model_dump()
    raw["schema_version"] = 2
    raw["objectives"][0]["kind"] = {"BUSINESS_ANALYTICS": "SALES_ANALYSIS", "GENERAL_CHAT": "GREETING"}[
        candidate.primary.kind
    ]
    return StructuredIntentV2.model_validate(raw)


def _complete_knowledge(candidate: StructuredIntentV3, source: RegisteredSource) -> bool:
    objective = candidate.primary
    if (len(candidate.objectives) != 1 or objective.kind != "KNOWLEDGE_QA" or objective.necessity != "REQUIRED"
            or candidate.constraints or candidate.deliveries or objective.metrics or objective.time is not None
            or len(candidate.segments) != len(source.segments)):
        return False
    claims = {claim.source.segment_id: claim for claim in candidate.segments}
    for segment in source.segments:
        claim = claims.get(segment.id)
        if claim is None or (claim.source.start, claim.source.end) != (segment.start, segment.end):
            return False
        if segment.id == objective.source.segment_id:
            if (standalone_politeness(segment.text) or claim.role != "PRIMARY"
                    or claim.objective_id != objective.id or claim.source != objective.source):
                return False
        elif claim.role != "POLITE" or not standalone_politeness(segment.text):
            return False
    return True


def _unsupported_v2_obligation(candidate: StructuredIntentV2) -> RejectedIntent | None:
    if candidate.primary.necessity != "REQUIRED" or candidate.primary.kind == "UNKNOWN":
        return RejectedIntent(RejectionKind.CLARIFICATION_REQUIRED, "UNKNOWN_OBJECTIVE")
    if len(candidate.objectives) != 1 or candidate.constraints or candidate.deliveries:
        return RejectedIntent(RejectionKind.UNSUPPORTED, "UNSUPPORTED_V2_OBLIGATION")
    return None
