"""知识工具只允许模型选择本轮已核验的原文编号。"""

import json
import re
from dataclasses import dataclass, field
from unicodedata import normalize

from openai.types.chat import ChatCompletionToolParam

from app.knowledge.retrieval import KnowledgeHit
from app.semantics.decision import ExecutionBinding

TOOL_NAME = "search_store_knowledge"
TOP_K = 3
CONTEXT_BYTES_LIMIT = 16 * 1024
KNOWLEDGE_TOOL: ChatCompletionToolParam = {
    "type": "function",
    "function": {"name": TOOL_NAME, "description": "查询当前门店知识库。",
                 "parameters": {"type": "object", "properties": {"query": {"type": "string"}},
                                "required": ["query"], "additionalProperties": False}},
}


@dataclass(frozen=True)
class KnowledgeAnswer:
    tool_call_id: str
    query: str = field(repr=False)
    quotes: tuple[tuple[KnowledgeHit, str], ...] = field(repr=False)
    binding: ExecutionBinding | None = None


def bounded_quotes(query: str, hits: tuple[KnowledgeHit, ...]) -> tuple[tuple[KnowledgeHit, str], ...]:
    # 保守的字面证据门禁。排名和模型置信度均不参与判定。
    topic = normalize("NFKC", query).casefold().strip().rstrip("?。!")
    topic = re.sub(r"(?:是什么|有哪些|怎么规定)$", "", topic).strip()
    if not 2 <= len(topic) <= 80:
        return ()
    boundary = r"(?<![a-z0-9-])" if topic[0].isascii() and topic[0].isalnum() else ""
    end = r"(?![a-z0-9-])" if topic[-1].isascii() and topic[-1].isalnum() else ""
    anchor = re.compile(boundary + re.escape(topic) + end)
    selected = []
    seen = set()
    for hit in hits:
        excerpt = hit.text.encode("utf-8")[:512].decode("utf-8", errors="ignore")
        key = normalize("NFKC", excerpt).casefold()
        if key not in seen and anchor.search(key):
            seen.add(key)
            selected.append((hit, excerpt))
            if len(selected) == TOP_K:
                break
    return tuple(selected)


def unique_fields(pairs: list[tuple[str, object]]) -> dict[str, object]:
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("Repeated knowledge field")
    return result


def citation_numbers(content: str, size: int) -> tuple[int, ...]:
    if len(content) > 256:
        raise ValueError("Invalid citation result")
    value = json.loads(content, object_pairs_hook=unique_fields)
    if not isinstance(value, dict) or set(value) != {"citations"}:
        raise ValueError("Invalid citation result")
    numbers = value["citations"]
    if (not isinstance(numbers, list) or len(numbers) > size
            or any(type(number) is not int or not 1 <= number <= size for number in numbers)
            or len(set(numbers)) != len(numbers)):
        raise ValueError("Invalid citation result")
    return tuple(numbers)
