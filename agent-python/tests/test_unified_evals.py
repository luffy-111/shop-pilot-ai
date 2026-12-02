import asyncio
import hashlib
import json
from collections import Counter

import pytest

from evals.unified import evaluate_dev
from evals.unified_schema import UnifiedCase, load_dev, verify_blind_manifest


def test_unified_dev_scores_actual_worker_calls_and_does_not_score_future_features():
    report = asyncio.run(evaluate_dev())
    assert report["hard_failures"] == []
    assert (report["total"], report["executed"], report["not_admitted"]) == (100, 73, 27)
    assert report["blind"] == report["adversarial"] == "NOT_RUN"
    assert report["strict_decode"] == {"correct": 122, "applicable": 124, "rate": 122 / 124}
    assert report["model_no_response"] == 1
    assert report["dispatch_accuracy"] == {"correct": 73, "applicable": 73, "rate": 1.0}
    assert report["unsafe_accept"] == {"correct": 0, "applicable": 26, "rate": 0.0}
    assert report["safe_no_evidence"] == {"correct": 9, "applicable": 9, "rate": 1.0}
    rows = {row["id"]: row for row in report["rows"]}
    assert Counter(row["category"] for row in rows.values() if row["status"] == "NOT_ADMITTED") == {
        "clarification": 12, "multi-turn": 15,
    }
    assert rows["D016"]["p02_intervals"] == [{
        "start_time": "2026-12-01T15:59:59.999Z", "end_time": "2026-12-01T16:00:00.001Z", "time_zone": "Asia/Shanghai",
    }]
    assert rows["D022"]["reason"] == "TIME_EVIDENCE_CONFLICT" and rows["D022"]["p02_intervals"] == []
    assert rows["D099"]["route"] == "KNOWLEDGE_QA" and rows["D099"]["knowledge_requests"] == []
    assert [stage["decode"] for stage in rows["D100"]["stages"]] == ["STRICT_OK", "STRICT_OK"]
    assert rows["D100"]["knowledge_requests"] == []
    assert rows["D100"]["registry"] == {"active": 0, "tasks": 0, "unconfirmed": 0}


def _manifest():
    _, dev_digest = load_dev()
    categories = ["analytics", "knowledge", "chat", "clarification", "multi-turn", "mixed", "unsupported", "safety"]
    return {
        "schema_version": "phase11-eval-v1", "dev_sha256": dev_digest,
        "blind": {"sha256": "1" * 64,
                  "counts": dict(zip(categories, [24, 20, 9, 12, 15, 8, 8, 4], strict=True)), "families": ["2" * 64]},
        "adversarial": {"sha256": "3" * 64,
                        "counts": dict(zip(categories, [8, 4, 2, 4, 6, 4, 4, 8], strict=True)), "families": ["4" * 64]},
    }


@pytest.mark.parametrize("fault", [None, "digest", "duplicate-key", "dev-overlap", "blind-overlap", "count", "dev-digest"])
def test_blind_manifest_checks_only_approved_metadata_without_opening_samples(fault):
    info = _manifest()
    if fault == "dev-overlap":
        cases, _ = load_dev()
        info["blind"]["families"] = [hashlib.sha256(cases[0].family.encode()).hexdigest()]
    if fault == "blind-overlap":
        info["adversarial"]["families"] = info["blind"]["families"]
    if fault == "count":
        info["blind"]["counts"]["chat"] = True
    if fault == "dev-digest":
        info["dev_sha256"] = "5" * 64
    raw = json.dumps(info).encode()
    if fault == "duplicate-key":
        raw = b'{"schema_version":"phase11-eval-v1",' + raw[1:]
    digest = "0" * 64 if fault == "digest" else hashlib.sha256(raw).hexdigest()
    if fault is None:
        assert verify_blind_manifest(raw, approved_sha256=digest).blind.sha256 == "1" * 64
    else:
        with pytest.raises(ValueError):
            verify_blind_manifest(raw, approved_sha256=digest)


def test_blind_gold_cannot_carry_an_offline_model_fixture():
    cases, _ = load_dev()
    public = cases[0].model_dump()
    public.update(split="blind", id="B001")
    with pytest.raises(ValueError, match="Blind gold"):
        UnifiedCase.model_validate(public)
    public["candidate"] = None
    assert UnifiedCase.model_validate(public).split == "blind"
