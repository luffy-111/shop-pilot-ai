"""只分发程序已批准且与本轮授权绑定的能力。"""

from app.schemas import KNOWLEDGE_ACTION, P01Context
from app.semantics.decision import ApprovedGreeting, ApprovedIntent, ApprovedKnowledge, ApprovedSales


class IntentRouter:
    @staticmethod
    def select(decision: ApprovedIntent, context: P01Context) -> ApprovedIntent | None:
        if not isinstance(decision, (ApprovedGreeting, ApprovedSales, ApprovedKnowledge)) or not decision.binding.matches(context):
            return None
        if isinstance(decision, ApprovedSales) and "sales.read" not in context.allowed_actions:
            return None
        if isinstance(decision, ApprovedKnowledge) and (
            KNOWLEDGE_ACTION not in context.allowed_actions or decision.query != context.question
        ):
            return None
        return decision
