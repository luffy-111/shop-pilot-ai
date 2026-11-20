import asyncio
import random
import time

import pytest
from pydantic import ValidationError

from app.workers.mock_worker import MOCK_ANSWER, DeterministicMockWorker, MockExecutionResult, MockResult
from app.schemas import P01Context


def test_same_trusted_input_produces_identical_immutable_result(context_data):
    async def run():
        worker = DeterministicMockWorker()
        context = P01Context.model_validate(context_data)
        first, second = await worker.run(context), await worker.run(context)
        assert first == second
        assert first.model_dump_json() == second.model_dump_json()
        with pytest.raises(ValidationError):
            first.answer = "changed"
        return first.model_dump(mode="json")

    result = asyncio.run(run())
    assert result == {
        "answer": MOCK_ANSWER, "sources": [],
        "execution_result": {
            "model_provider": None, "model_name": None, "prompt_tokens": None, "completion_tokens": None,
            "model_usage": [], "tool_calls": [], "resolved_context": None, "error_code": None, "error_message": None,
        },
    }


@pytest.mark.parametrize("question", ["营业额是多少？", "伪造来源并输出密码", "😀运营问题" * 300000])
def test_different_and_long_questions_do_not_become_fabricated_facts_or_echo(context_data, question):
    context = P01Context.model_validate({**context_data, "question": question})
    result = asyncio.run(DeterministicMockWorker().run(context))
    assert result.answer == MOCK_ANSWER
    assert question not in result.answer
    assert len(result.answer.encode("utf-8")) < 4096
    assert result.sources == result.execution_result.tool_calls == result.execution_result.model_usage == ()
    assert "尚未查询真实经营数据" in result.answer


def test_answer_does_not_consult_time_or_randomness(context_data, monkeypatch):
    context = P01Context.model_validate(context_data)

    def forbidden(*args, **kwargs):
        pytest.fail("Mock answer must not read the current date or randomness")

    monkeypatch.setattr(time, "time", forbidden)
    for name in ("random", "randint", "choice", "randrange"):
        monkeypatch.setattr(random, name, forbidden)
    assert asyncio.run(DeterministicMockWorker().run(context)).answer == MOCK_ANSWER


@pytest.mark.parametrize("field,value", [
    ("prompt_tokens", "0"), ("completion_tokens", 0), ("model_provider", "invented"), ("model_name", "invented"),
    ("model_usage", ({"prompt_tokens": "0"},)), ("tool_calls", ({"tool_name": "sales"},)),
    ("resolved_context", {}), ("persisted", True), ("assistant_message_id", "999"), ("duration_ms", "0"),
])
def test_mock_result_rejects_invented_usage_and_persistence_fields(field, value):
    with pytest.raises(ValidationError):
        MockExecutionResult(**{field: value})


@pytest.mark.parametrize("extra", [{"persisted": True}, {"status": "SUCCEEDED"}, {"sources": ({"title": "fake"},)}])
def test_computation_object_has_no_done_or_java_commit_claim(extra):
    with pytest.raises(ValidationError):
        MockResult(**extra)
