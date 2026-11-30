"""混合索引的稀疏编码边界。分词、词表和权重由同版本编码器管理。"""

import math
import re
import unicodedata
from collections import Counter
from dataclasses import dataclass
from hashlib import sha256
from typing import Protocol


_MAX_TERMS = 256
_HAN_FIRST, _HAN_EXTENSION_END = 0x3400, 0x4DBF
_HAN_MAIN_FIRST, _HAN_LAST = 0x4E00, 0x9FFF
_HAN_EXTENSION_SIZE = _HAN_EXTENSION_END - _HAN_FIRST + 1
_HAN_SIZE = _HAN_EXTENSION_SIZE + _HAN_LAST - _HAN_MAIN_FIRST + 1
_LEXEMES = re.compile(r"[\u3400-\u4dbf\u4e00-\u9fff]+|[a-z0-9]+(?:-[a-z0-9]+)*")


@dataclass(frozen=True)
class SparseEncoding:
    indices: tuple[int, ...]
    values: tuple[float, ...]

    def __post_init__(self) -> None:
        if (
            type(self.indices) is not tuple or type(self.values) is not tuple
            or len(self.indices) != len(self.values) or len(self.indices) > _MAX_TERMS
            or any(type(index) is not int or not 0 <= index < 2**32 for index in self.indices)
            or any(left >= right for left, right in zip(self.indices, self.indices[1:]))
            or any(type(value) not in {int, float} or not 1e-38 <= value <= 3.402823466e38 or not math.isfinite(value)
                   for value in self.values)
        ):
            raise ValueError("Invalid sparse encoding")


class SparseEncoder(Protocol):
    @property
    def profile_id(self) -> str: ...

    def encode(self, text: str) -> SparseEncoding: ...


def _han_index(character: str) -> int:
    point = ord(character)
    return point - _HAN_FIRST if point <= _HAN_EXTENSION_END else _HAN_EXTENSION_SIZE + point - _HAN_MAIN_FIRST


class LexicalSparseEncoder:
    """固定的 Unicode 字符词表与编号桶，无语料统计或可变状态。"""

    profile_id = "zh-lexical-v1"

    def __init__(self) -> None:
        if unicodedata.unidata_version != "14.0.0":
            raise ValueError("zh-lexical-v1 requires Unicode data 14.0.0")

    def encode(self, text: str) -> SparseEncoding:
        if not isinstance(text, str) or len(text) > 800 or re.search(r"[\ud800-\udfff]", text):
            raise ValueError("Invalid sparse input")
        normalized = "".join(
            "-" if unicodedata.category(ch) == "Pd" or ch == "−" else str(unicodedata.decimal(ch, ch))
            for ch in unicodedata.normalize("NFKC", text).casefold()
        )
        counts: Counter[int] = Counter()
        for match in _LEXEMES.finditer(normalized):
            token = match[0]
            if token.isascii():
                if len(token) <= 64:
                    # 高位命名空间为固定 ASCII 词项桶，避免与汉字坐标冲突。
                    bucket = int.from_bytes(sha256(token.encode("ascii")).digest()[:4], "big")
                    counts[bucket | 0x80000000] += 1
            elif len(token) == 1:
                counts[_han_index(token)] += 1
            else:
                counts.update(_HAN_SIZE + _han_index(left) * _HAN_SIZE + _han_index(right)
                              for left, right in zip(token, token[1:]))
        weighted = [(index, float(min(count, 4) * (2 if index >= 0x80000000 else 1)))
                    for index, count in counts.items()]
        kept = sorted(sorted(weighted, key=lambda item: (-item[1], item[0]))[:_MAX_TERMS])
        return SparseEncoding(tuple(index for index, _ in kept), tuple(weight for _, weight in kept))
