"""第二次抽取只读取原文，没有查看首次候选的接口。"""

from app.semantics.intent import StructuredIntent
from app.semantics.interpreter import extract_intent, extract_intent_v2
from app.semantics.intent_v2 import StructuredIntentV2
from app.semantics.model_session import SemanticModelSession
from app.semantics.output_format import StructuredOutputMode
from app.semantics.segments import RegisteredSource


class SemanticReviewer:
    def __init__(self, mode: StructuredOutputMode = StructuredOutputMode.JSON_SCHEMA) -> None:
        self._mode = mode

    async def review(self, question: str, session: SemanticModelSession) -> StructuredIntent:
        return await extract_intent(
            question, session, "REVIEW",
            "独立梳理原文中的每个业务目标。先找会影响指标、归属或区间的排除项和限制，再抽取需要查询的内容。",
            self._mode,
        )

    async def review_v2(self, source: RegisteredSource, session: SemanticModelSession) -> StructuredIntentV2:
        return await extract_intent_v2(
            source, session, "REVIEW",
            "独立审查每个原文片段。先查明否定、范围、附加目标、交付和未解释内容，再提取完整任务。",
            self._mode,
        )
