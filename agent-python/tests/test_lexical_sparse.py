import json
import os
import subprocess
import sys

import pytest

from app.clients.sparse_vectors import LexicalSparseEncoder, SparseEncoding


def test_versioned_vocabulary_preserves_han_pairs_and_whole_sku():
    encoder = LexicalSparseEncoder()
    same = encoder.encode("库存 ｓｋｕ－００７")
    assert encoder.profile_id == "zh-lexical-v1"
    assert same == encoder.encode("库存 SKU−007") == encoder.encode("库存 sKu-٠٠٧")
    assert same == SparseEncoding((encoder.encode("库存").indices[0], encoder.encode("sku-007").indices[0]), (1., 2.))
    assert set(same.indices).isdisjoint(encoder.encode("SKU-07 SKU SKU-008 007").indices)
    assert len(encoder.encode("退款规则").indices) == 3
    assert encoder.encode("一") == SparseEncoding((6592,), (1.,))


def test_term_frequency_caps_and_bounded_output_are_stable():
    encoder = LexicalSparseEncoder()
    weighted = encoder.encode(("退款 SKU-007 " * 8).strip())
    assert weighted.values == (4., 8.)
    text = "".join(chr(code) for code in range(0x4E00, 0x4E00 + 360))
    assert len(encoder.encode(text).indices) == 256
    assert encoder.encode(text + " SKU-007").indices[-1] == weighted.indices[-1]
    assert encoder.encode("🙂!? " + "a" * 65) == SparseEncoding((), ())
    assert len(encoder.encode("a" * 64).indices) == 1


@pytest.mark.parametrize("value", [None, "店" * 801, "\ud800"])
def test_encoder_rejects_oversized_or_invalid_input(value):
    with pytest.raises(ValueError, match="Invalid sparse input"):
        LexicalSparseEncoder().encode(value)


def test_profile_is_independent_of_python_hash_seed_and_process():
    query = "退款规则 ＳＫＵ－００７ 㐀一 ŠKU ①"
    script = ("import json; from app.clients.sparse_vectors import LexicalSparseEncoder; "
              f"result = LexicalSparseEncoder().encode({query!a}); print(json.dumps([result.indices, result.values]))")
    local = LexicalSparseEncoder().encode(query)
    expected = [list(local.indices), list(local.values)]
    for seed in ("42", "8675309"):
        child_output = subprocess.check_output([sys.executable, "-B", "-c", script],
                                               env={**os.environ, "PYTHONHASHSEED": seed}, timeout=5)
        assert json.loads(child_output) == expected
