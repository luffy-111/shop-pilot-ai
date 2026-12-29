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
    r"(?:顾客|消费者|客户|用户|普通商品|商品)?"
    r"(?:(?:自|从)?(签收|收到)(?:商品)?(?:之日)?(?:起|后))?"
    r"([1-9][0-9]{0,3}|[一二三四五六七八九十百]{1,5})(?:个)?(?:自然)?[天日]内"
    r"(?:可以?|能)(?:申请)?退货(?=[。.!！\r\n]|$)"
)


# 自废必须明确指向本文；提及其他文件不撤销本文件。
_SELF_REVOKED = re.compile(
    r"(?<!版)(?<!旧)(?:本|此|该篇)(?:文件|文档|文|规定|政策|办法|规则|公告|通知|制度)"
    r"(?:现已|已经|已|即日起|现)?(?:废止|作废|失效|停用|不再有效|被?撤销|不再适用(?!于)|(?:被|由)新版(?:本|政策|规定|文件|规则)?(?:替代|取代))"
    r"|(?:上述|以上)(?:内容|规定|规则|条款)(?:已)?(?:无效|作废|废止|撤销|不再适用(?!于))"
)
_UNOFFICIAL = re.compile(
    r"(?:历史|旧版)(?:规则|政策|版本|草案)"
    r"|拟定|拟(?:实行|实施|推出|支持|调整|开放)|(?:未经|未)(?:获批|批准|审批通过)"
    r"|(?:本店|门店|我们|正在)计划|(?<!会员)(?<!积分)计划(?:将|下月|明年|于|自|在|从|推出|实施|实行|支持|允许|提供|调整|试行|开放)"
    r"|(?:如果|若)(?:本店|我们|门店)(?:将来|未来|以后|打算|考虑|支持|允许|推出|实行)"
    r"|草案|讨论稿|征求意见|待(?:定|确认|审批|核实)|尚在讨论|仅供讨论|讨论用|假如|假设|未生效|"
    r"(?:其他|其它|别的|外地|他)(?:门店|店铺|分店|店)|不适用(?:于)?本店|"
    r"^(?:已废止|已作废|已失效|过期政策)|staffasked|draftpolicy|仅作参考|不作为.*依据"
)
_INQUIRY = re.compile(r"(?:员工|店员|客户|顾客)(?:曾)?(?:询问|提问|咨询|问)")
_FAQ_REPLY = re.compile(r"(?:\?|\n)\s*(?:官方|正式|客服|门店)?(?:答|回答|答复|回复)\s*:\s*")
_CONDITION = re.compile(r"除外|不适用|例外|仅限|仅适用|除非|但不|不含|定制|节假日|满\d|免配送费|另有规定|except")
_ASSERTION = re.compile(r"支持|允许|禁止|不得|可以|可退|可申请|不接受|凭|领取|需提供|[0-9一二三四五六七八九十]+(?:个)?(?:自然)?[天日点时元公里]|[0-9]:| is ")


_SCOPED_RETURN = re.compile(
    r"(?m)^(?:普通)?商品(?:自|从)?(签收|收到)(?:商品)?(?:之日)?(?:起|后)"
    r"([1-9][0-9]{0,3}|[一二三四五六七八九十百]{1,5})(?:个)?(?:自然)?[天日]内"
    r"(?:可以?|能)(?:申请)?退货(?=[。.!！\r\n]|$|,但)"
)


def _compact(text: str) -> str:
    return re.sub(r"[\W_]+", "", normalize("NFKC", text).casefold())


_DURATION = re.compile(r"(?:\d+|[一二三四五六七八九十百]+)(?:个)?(?:自然)?[天日]")


def _authoritative(key: str, anchor: re.Pattern[str], return_question: bool) -> bool:
    # FAQ 只有明确的答复部分可以支持断言，不能用疑问中的数字补全答复。
    reply = _FAQ_REPLY.search(key)
    if reply:
        answer = key[reply.end():]
        if "?" in answer or _INQUIRY.search(_compact(answer)):
            return False
        if not anchor.search(answer) and not (return_question and "退货" in answer):
            return False
        # 期限必须由答复中的退货条款独立确认，不能借用问题或其他事项的数字。
        asked = set(_DURATION.findall(_compact(key[:reply.start()])))
        if asked and "退货" in key:
            terms = re.split(r"[。!?;，,\n]", answer)
            if len(asked) != 1 or not any(
                "退货" in term and set(_DURATION.findall(_compact(term))) == asked for term in terms
            ):
                return False
        key = answer
    elif "?" in key:
        return False
    if return_question and len(set(_DURATION.findall(_compact(key)))) > 1:
        return False
    if re.search(r"是否|能否|可否|吗[。!]*$|不确定|未知|待补充|未确定|尚不明确", key):
        return False
    # 店铺手册常用“标题：内容”，目录和操作说明不一定含数字或许可动词。
    title, sep, body = key.partition(":")
    if sep and anchor.fullmatch(title.strip("# ")):
        return len(_compact(body)) >= 2
    return bool(_ASSERTION.search(key))


def bounded_quotes(
    query: str, hits: tuple[KnowledgeHit, ...], *, exchange_paraphrases: bool = False,
) -> tuple[tuple[KnowledgeHit, str], ...]:
    # 排名和模型置信度均不参与证据判定。
    topic = normalize("NFKC", query).casefold().strip().rstrip("?。!")
    topic = re.sub(r"(?:是什么|有哪些|怎么规定)$", "", topic).strip()
    # 没有可信的原件总块数，不能根据召回摘录判定整份政策的状态。
    if not 2 <= len(topic) <= 80 or re.search(r"现行|有效性|仍然有效|是否有效|是否废止|最新|全部|完整|全文", _compact(topic)):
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
    # 每条引用都必须可以独立展示。模型只能在完成冲突核验后选择编号。
    documents = {}
    for hit in hits:
        source = hit.source
        group = (source.document_id, source.index_attempt, source.index_config_id)
        blocks = hit.visible_blocks
        if not blocks or hit.text not in blocks:
            return ()
        # 同版本的所有候选必须来自相同的有序快照，不拼接缺失的上下文。
        if documents.setdefault(group, blocks) != blocks:
            return ()
    selected = {}
    for hit in hits:
        source = hit.source
        blocks = documents[source.document_id, source.index_attempt, source.index_config_id]
        if any(_SELF_REVOKED.search(_compact(block)) for block in blocks):
            continue
        key = normalize("NFKC", hit.text).casefold()
        direct = anchor.search(key)
        returns = set(_RETURN_POLICY.findall(key)) if return_question else set()
        if return_question:
            returns.update(_SCOPED_RETURN.findall(key))
        exchanges = set(support.findall(key)) if support else set()
        if not direct and not returns and not exchanges:
            if _CONDITION.search(_compact(key)) and not _UNOFFICIAL.search(_compact(key)):
                return ()
            continue
        if _UNOFFICIAL.search(_compact(key)) or (_INQUIRY.search(_compact(key)) and not _FAQ_REPLY.search(key)):
            continue
        if not _authoritative(key.strip(), anchor, return_question):
            return ()
        if len(returns) > 1 or len(exchanges) > 1:
            return ()
        if any(
            other != hit.text and (
                _CONDITION.search(_compact(other)) or anchor.search(normalize("NFKC", other).casefold())
                or (return_question and "退货" in _compact(other))
            ) for other in blocks
        ):
            return ()
        excerpt = hit.text.encode("utf-8")[:512].decode("utf-8", errors="ignore")
        if excerpt != hit.text:
            # 仅容忍截断处已在完整句后且余下全为同一重复填充字符。
            padding = re.search(r"(?<=[。.!！])([^\d\s])\1+$", hit.text)
            if not direct or not padding or padding.start() >= len(excerpt) or direct.end() > padding.start():
                return ()
        selected.setdefault(hit.text.strip(), (hit, excerpt))
    # 不猜测不同文本的先后或等价性，也不把不同块拼接为新证据。
    return tuple(selected.values()) if len(selected) == 1 else ()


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
