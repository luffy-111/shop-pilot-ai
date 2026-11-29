"""程序登记的原文区间，偏移为未归一化 Unicode 码点。"""

import re
from dataclasses import asdict, dataclass

_CLOSE = {"「": "」", "『": "』", "“": "”", "‘": "’", "《": "》", '"': '"', "'": "'"}
_CLOSERS = frozenset(_CLOSE.values())
_SEPARATOR = frozenset("，。！？；：、,.!?;:\n")
_JOIN = re.compile(r"并且|并(?=[\u4e00-\u9fff])|同时|另外|还有|以及|而且|但是")


@dataclass(frozen=True, slots=True)
class QuoteRange:
    start: int
    end: int
    parent_start: int | None


@dataclass(frozen=True, slots=True)
class Segment:
    id: int
    start: int
    end: int
    text: str
    quotes: tuple[QuoteRange, ...]


@dataclass(frozen=True, slots=True)
class RegisteredSource:
    question: str
    segments: tuple[Segment, ...]
    quotes_balanced: bool

    def prompt_ranges(self) -> list[dict[str, object]]:
        # 系统提示只承载程序生成的元数据，用户原文仍在 user 消息中。
        return [{"id": item.id, "start": item.start, "end": item.end,
                 "quotes": [asdict(quote) for quote in item.quotes]} for item in self.segments]


def register_source(question: str) -> RegisteredSource:
    segments: list[Segment] = []
    quotes: list[QuoteRange] = []
    stack: list[tuple[str, int]] = []
    quotes_balanced = True
    start = cursor = 0

    def emit(end: int) -> None:
        left, right = start, end
        while left < right and question[left].isspace():
            left += 1
        while right > left and question[right - 1].isspace():
            right -= 1
        if left < right:
            segments.append(Segment(len(segments) + 1, left, right, question[left:right], tuple(quotes)))
        quotes.clear()

    while cursor < len(question):
        char = question[cursor]
        if stack and stack[-1][0] == char:
            _, opening = stack.pop()
            quotes.append(QuoteRange(opening, cursor + 1, stack[-1][1] if stack else None))
        elif char in _CLOSE:
            stack.append((_CLOSE[char], cursor))
        elif char in _CLOSERS:
            quotes_balanced = False
        elif not stack:
            number_punctuation = (char in ".,:" and 0 < cursor < len(question) - 1
                                  and question[cursor - 1].isdecimal() and question[cursor + 1].isdecimal())
            if char in _SEPARATOR and not number_punctuation:
                emit(cursor)
                start = cursor + 1
            elif (join := _JOIN.match(question, cursor)) and cursor > start:
                emit(cursor)
                start = cursor
                cursor = join.end()
                continue
        cursor += 1
    # 缺少闭引号时保留原片段，覆盖核验需要独立解释其内容。
    for depth, (_, opening) in enumerate(stack):
        quotes.append(QuoteRange(opening, len(question), stack[depth - 1][1] if depth else None))
    emit(len(question))
    return RegisteredSource(question, tuple(segments), quotes_balanced and not stack)
