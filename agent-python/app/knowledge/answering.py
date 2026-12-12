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


_EXCHANGE_QUESTION = re.compile(
    r"([a-z][a-z0-9-]{0,31})(?: kit (?:exchange|replacement) (?:window|deadline|period)"
    r"|\s*套件\s*(?:的\s*)?(?:换货期限|换货时限|换货期)\s*(?:是?多少(?:个)?(?:自然)?[天日]|有多长|是?多久)?)"
)

# 仅识别泛指门店退货规则的问法，保留指定商品、额外条件和不同售后动作。
_RETURN_QUESTION = re.compile(
    r"(?:(?:本店|我们店铺|店里的商品|商品)的?)?"
    r"(?:退货规则|退货(?:期限|时限)(?:是?(?:多久|多少(?:个)?(?:自然)?[天日])|有多长)?"
    r"|(?:多久|多少(?:个)?(?:自然)?[天日])内(?:可以?|能)退货)"
)
_RETURN_POLICY = re.compile(
    r"(?m)^(?:#{1,6}[ \t]*)?退货(?:规则|期限|时限)[ \t]*(?:[:：][ \t]*|\r?\n(?:[ \t]*\r?\n)*[ \t]*)"
    r"(?:顾客|消费者|客户|用户|商品)?"
    r"(?:(?:自|从)?(签收|收到)(?:商品)?(?:之日)?(?:起|后))?"
    r"([1-9][0-9]{0,3}|[一二三四五六七八九十百]{1,5})(?:个)?(?:自然)?[天日]内"
    r"(?:可以?|能)(?:申请)?退货(?=[。.!！\r\n]|$)"
)


def bounded_quotes(
    query: str, hits: tuple[KnowledgeHit, ...], *, exchange_paraphrases: bool = False,
) -> tuple[tuple[KnowledgeHit, str], ...]:
    # 排名和模型置信度均不参与证据判定。
    topic = normalize("NFKC", query).casefold().strip().rstrip("?。!")
    topic = re.sub(r"(?:是什么|有哪些|怎么规定)$", "", topic).strip()
    if not 2 <= len(topic) <= 80:
        return ()
    boundary = r"(?<![a-z0-9-])" if topic[0].isascii() and topic[0].isalnum() else ""
    end = r"(?![a-z0-9-])" if topic[-1].isascii() and topic[-1].isalnum() else ""
    anchor = re.compile(boundary + re.escape(topic) + end)
    question = _EXCHANGE_QUESTION.fullmatch(topic) if exchange_paraphrases else None
    return_question = _RETURN_QUESTION.fullmatch(topic) is not None
    support = None
    if question is not None:
        item = re.escape(question[1])
        # 必须在一句完整原文里找到同一商品、换货期限和明确的起算规则。
        support = re.compile(rf"(?:^|[。.!?\n])\s*(?:the )?{item} kit exchange (?:window|period)"
                             rf" is (?:exactly )?([1-9][0-9]{{0,3}}) calendar days from (delivery|receipt)"
                             r"[ \t]*(?=[。.!?\n]|$)")
    selected = []
    seen = set()
    paraphrases = []
    terms = set()
    for hit in hits:
        excerpt = hit.text.encode("utf-8")[:512].decode("utf-8", errors="ignore")
        key = normalize("NFKC", excerpt).casefold()
        if key not in seen and anchor.search(key):
            seen.add(key)
            selected.append((hit, excerpt))
            if len(selected) == TOP_K:
                break
        elif return_question and excerpt == hit.text and key not in seen:
            matches = set(_RETURN_POLICY.findall(key))
            if matches:
                seen.add(key)
                terms.update(matches)
                paraphrases.append((hit, excerpt))
        elif support is not None and key not in seen:
            # 截断处不能充当句末，否则可能丢掉紧随其后的限定条件。
            matches = [match.groups() for match in support.finditer(key)
                       if match.end() < len(key) or len(excerpt) == len(hit.text)]
            if matches:
                seen.add(key)
                terms.update(matches)
                paraphrases.append((hit, excerpt))
    return tuple(selected or (paraphrases[:TOP_K] if len(terms) == 1 else ()))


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
