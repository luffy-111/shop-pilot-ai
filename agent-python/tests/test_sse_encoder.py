import json
from pathlib import Path
import re
from typing import get_args

import pytest
from pydantic import ValidationError

from app.workers.mock_worker import MockResult
from app.transport.sse_encoder import (
    DELTA_BYTES_LIMIT, MOCK_DELTA_BYTES_LIMIT, DeltaEvent, DoneEvent, ErrorCode, ErrorEvent, MockDoneResult,
    RealDoneEvent, SSEEncoder, SSEProtocolError, SourcesEvent, StatusEvent, encode_heartbeat, split_delta_text,
)


REQUEST_ID = "abcdefab-abcd-abcd-abcd-abcdefabcdef"
TIMESTAMP = "2026-11-11T02:00:00.123Z"


def common(seq=1, **overrides):
    return {"requestId": REQUEST_ID, "execution_id": "801", "conversation_id": "701", "seq": seq,
            "timestamp": TIMESTAMP, **overrides}


def encoder():
    return SSEEncoder(execution_id="801", conversation_id="701", request_id=REQUEST_ID)


def start(stream):
    return stream.encode(StatusEvent(**common(), stage="planning", message="正在生成测试响应"))


def done_result(code=None, message=None):
    values = MockResult().execution_result.model_dump()
    return MockDoneResult(**{**values, "error_code": code, "error_message": message})


def decode(frame):
    assert type(frame) is bytes
    lines = frame.split(b"\n")
    assert len(lines) == 4 and lines[-2:] == [b"", b""]
    assert lines[0].startswith(b"event: ")
    assert lines[1].startswith(b"data: ")
    assert b"\r" not in frame
    return lines[0][7:].decode("ascii"), json.loads(lines[1][6:].decode("utf-8"))


def real_payload():
    return json.loads((Path(__file__).resolve().parents[2] / "docs/fixtures/b3-3-real-done.json").read_bytes())


def test_real_done_shared_vector_preserves_unknown_usage_and_requires_the_configured_mode():
    payload = real_payload()
    terminal = RealDoneEvent.model_validate_json(json.dumps(payload))
    stream = SSEEncoder(execution_id="801", conversation_id="701", request_id=payload["requestId"],
                        real_validation=True)
    stream.encode(StatusEvent(**common(requestId=payload["requestId"]), stage="generating", message="ready"))
    mock = DoneEvent(**common(2, requestId=payload["requestId"]), status="SUCCEEDED", execution_result=done_result())
    with pytest.raises(SSEProtocolError, match="mode mismatch"):
        stream.encode(mock)
    assert decode(stream.encode(terminal)) == ("done", payload)
    with pytest.raises(SSEProtocolError, match="after encoded done"):
        stream.encode(terminal)


@pytest.mark.parametrize("change", [
    "negative", "numeric", "padded", "overflow", "sum_overflow", "sum_mismatch", "model_missing", "outcome",
    "model_id", "model_sequence", "tool_id", "tool_sequence", "model_reference", "missing_tool", "result", "argument",
])
def test_invalid_real_result_cannot_encode_a_success(change):
    payload = real_payload()
    result = payload["execution_result"]
    model, final = result["model_usage"]
    tool = result["tool_calls"][0]
    if change in {"negative", "numeric", "padded", "overflow"}:
        model["prompt_tokens"] = {"negative": "-1", "numeric": 0, "padded": "00", "overflow": str(1 << 63)}[change]
    elif change == "sum_overflow":
        model["completion_tokens"] = str((1 << 63) - 1)
    elif change == "sum_mismatch":
        result["prompt_tokens"] = "0"
    elif change == "model_missing":
        final["model"] = None
    elif change == "outcome":
        final["outcome"] = "FAILED"
    elif change == "model_id":
        final["model_call_id"] = model["model_call_id"]
    elif change == "model_sequence":
        final["call_seq"] = 3
    elif change == "tool_id":
        result["tool_calls"].append({**tool, "tool_seq": 2})
    elif change == "tool_sequence":
        tool["tool_seq"] = 2
    elif change == "model_reference":
        tool["model_call_id"] = final["model_call_id"]
    elif change == "missing_tool":
        result["tool_calls"] = []
    elif change == "result":
        tool["result"] = {"sales_amount": "99.00"}
    else:
        tool["arguments"]["end_time"] = "2026-11-02T00:00:00+08:00"
    with pytest.raises(ValidationError):
        RealDoneEvent.model_validate_json(json.dumps(payload))


def test_largest_real_history_and_exact_encoded_frame_limit():
    payload = real_payload()
    result = payload["execution_result"]
    first, last = result["model_usage"]
    tool = result["tool_calls"][0]
    model_name = "曜😀" * 64
    result["model_name"] = model_name
    result["model_usage"] = []
    result["tool_calls"] = []
    for seq in range(1, 7):
        call = {**(first if seq < 6 else last), "call_seq": seq, "model": model_name,
                "model_call_id": f"22222222-2222-4222-8222-{seq:012d}"}
        result["model_usage"].append(call)
        if seq < 6:
            result["tool_calls"].append({**tool, "tool_seq": seq, "model_call_id": call["model_call_id"],
                                         "tool_call_id": "\x00" * 63 + str(seq)})
    terminal = RealDoneEvent.model_validate_json(json.dumps(payload))

    def new_stream():
        return SSEEncoder(execution_id="801", conversation_id="701", request_id=payload["requestId"],
                          real_validation=True)

    def status(text):
        return StatusEvent(**common(requestId=payload["requestId"]), stage="generating", message=text)

    prefix = '\"\n你好😀'
    padding = 16384 - len(new_stream().encode(status(prefix)))
    with pytest.raises(SSEProtocolError, match="16 KiB"):
        new_stream().encode(status(prefix + "x" * (padding + 1)))
    stream = new_stream()
    assert len(stream.encode(status(prefix + "x" * padding))) == 16384
    assert len(stream.encode(terminal)) <= 16384


def test_five_internal_event_formats_and_error_done_fields():
    stream = encoder()
    frames = [start(stream)]
    frames.append(stream.encode(SourcesEvent(**common(2), items=())))
    frames.append(stream.encode(DeltaEvent(**common(3), text="测试回答")))
    frames.append(stream.encode(ErrorEvent(**common(4), code="INTERNAL_ERROR", message="输出中断", retryable=False)))
    frames.append(stream.encode(DoneEvent(**common(5), status="PARTIAL",
                                         execution_result=done_result("INTERNAL_ERROR", "输出中断"))))
    assert [decode(frame)[0] for frame in frames] == ["status", "sources", "delta", "error", "done"]
    assert [decode(frame)[1]["seq"] for frame in frames] == [1, 2, 3, 4, 5]
    assert set(decode(frames[0])[1]) == {*common(), "stage", "message"}
    assert set(decode(frames[1])[1]) == {*common(), "items"}
    assert decode(frames[1])[1]["items"] == []
    assert set(decode(frames[2])[1]) == {*common(), "text"}
    assert set(decode(frames[3])[1]) == {*common(), "code", "message", "retryable"}
    assert set(decode(frames[4])[1]) == {*common(), "status", "execution_result"}
    assert stream.done_encoded
    stream.require_encoded_done()


def test_normal_mock_done_reuses_calculation_result_without_persistence_claims():
    stream, result = encoder(), MockResult()
    start(stream)
    stream.encode(DeltaEvent(**common(2), text=result.answer))
    _, payload = decode(stream.encode(DoneEvent(**common(3), status="SUCCEEDED",
                                               execution_result=MockDoneResult.model_validate(result.execution_result.model_dump()))))
    assert payload["execution_result"] == result.execution_result.model_dump(mode="json")
    assert not {"persisted", "assistant_message_id", "duration_ms", "answer"} & payload.keys()
    assert not {"persisted", "assistant_message_id", "duration_ms", "answer"} & payload["execution_result"].keys()


@pytest.mark.parametrize("model,extra", [
    (StatusEvent, {"stage": "planning", "message": "m"}), (DeltaEvent, {"text": "x"}),
    (SourcesEvent, {"items": ()}), (ErrorEvent, {"code": "INTERNAL_ERROR", "message": "m", "retryable": False}),
    (DoneEvent, {"status": "SUCCEEDED", "execution_result": done_result()}),
])
@pytest.mark.parametrize("forbidden", ["id", "event", "retry", "data", "merchant_id", "grant", "persisted"])
def test_event_models_forbid_unapproved_fields(model, extra, forbidden):
    with pytest.raises(ValidationError):
        model(**common(), **extra, **{forbidden: "not-allowed"})


@pytest.mark.parametrize("model,extra", [
    (StatusEvent, {"stage": "planning", "message": "m"}), (DeltaEvent, {"text": "x"}),
    (SourcesEvent, {"items": ()}), (ErrorEvent, {"code": "INTERNAL_ERROR", "message": "m", "retryable": False}),
    (DoneEvent, {"status": "SUCCEEDED", "execution_result": done_result()}),
])
def test_all_wire_fields_are_required_and_json_schema_forbids_extra(model, extra):
    schema = model.model_json_schema()
    assert schema["additionalProperties"] is False
    assert set(schema["required"]) == {*common(), *extra}
    for field in common():
        payload = {**common(), **extra}
        del payload[field]
        with pytest.raises(ValidationError):
            model.model_validate(payload)


@pytest.mark.parametrize("field,value", [
    ("seq", True), ("seq", 0), ("seq", -1), ("seq", "1"), ("seq", 1.0),
    ("execution_id", 801), ("execution_id", "0"), ("execution_id", "9223372036854775808"),
    ("conversation_id", "0701"), ("requestId", REQUEST_ID.upper()), ("timestamp", "2026-11-11T02:00:00Z"),
    ("timestamp", "2026-11-11T10:00:00.123+08:00"), ("timestamp", "2026-02-30T02:00:00.123Z"),
])
def test_common_fields_preserve_strict_id_seq_and_utc_types(field, value):
    with pytest.raises(ValidationError):
        StatusEvent(**common(**{field: value}), stage="planning", message="m")


@pytest.mark.parametrize("stage", ["accepted", "persisting", "tool_running", "retrieving", "unknown"])
def test_mock_status_cannot_claim_java_persistence_or_nonexistent_tools(stage):
    with pytest.raises(ValidationError):
        StatusEvent(**common(), stage=stage, message="m")


@pytest.mark.parametrize("invalid", ["delta", "event: done\n", {"event": "done"}, None, b"\xff"])
def test_arbitrary_event_types_cannot_inject_protocol(invalid):
    with pytest.raises(SSEProtocolError):
        encoder().encode(invalid)


def test_unregistered_subclass_cannot_change_event_name_or_fields():
    class UnapprovedStatus(StatusEvent):
        extra_field: str

    event = UnapprovedStatus(**common(), stage="planning", message="m", extra_field="hidden")
    with pytest.raises(SSEProtocolError):
        encoder().encode(event)


@pytest.mark.parametrize("text", ["中文😀", '引号"、反斜杠\\、回车\r换行\n', "x\n\nevent: done\ndata: {}\nid: forged\nretry: 0", "\x00\t\u2028\u2029"])
def test_text_is_json_escaped_and_never_creates_additional_protocol_lines(text):
    stream = encoder()
    start(stream)
    frame = stream.encode(DeltaEvent(**common(2), text=text))
    name, payload = decode(frame)
    assert name == "delta"
    assert payload["text"] == text
    assert frame.count(b"\nevent:") == frame.count(b"\nid:") == frame.count(b"\nretry:") == 0


@pytest.mark.parametrize("text", ["x" * 4096, "中" * 1365 + "a", "😀" * 1024])
def test_four_kib_delta_boundary_uses_utf8_bytes(text):
    assert len(text.encode("utf-8")) == DELTA_BYTES_LIMIT
    stream = encoder()
    start(stream)
    frame = stream.encode(DeltaEvent(**common(2), text=text))
    assert decode(frame)[1]["text"] == text
    assert stream.delta_bytes == 4096


@pytest.mark.parametrize("text", ["x" * 4097, "中" * 1366, "😀" * 1025, "", b"\xff", "\ud800", "\udfff"])
def test_oversized_empty_or_invalid_unicode_delta_is_rejected(text):
    with pytest.raises(ValidationError):
        DeltaEvent(**common(2), text=text)


def test_split_preserves_unicode_characters_and_exact_text():
    text = ("中😀a\r\n" * 2000) + "末尾"
    fragments = list(split_delta_text(text))
    assert "".join(fragments) == text
    assert len(fragments) > 1
    assert all(0 < len(fragment.encode("utf-8")) <= 4096 for fragment in fragments)
    assert all(fragment.encode("utf-8").decode("utf-8") == fragment for fragment in fragments)


@pytest.mark.parametrize("text", [b"\xff", "valid\ud800invalid"])
def test_split_rejects_invalid_input_without_silent_truncation(text):
    with pytest.raises(SSEProtocolError):
        list(split_delta_text(text))


def test_cumulative_sixty_four_kib_boundary_and_failure_does_not_consume_seq():
    stream = encoder()
    start(stream)
    for _ in range(16):
        stream.encode(DeltaEvent(**common(stream.next_seq), text="😀" * 1024))
    assert stream.delta_bytes == MOCK_DELTA_BYTES_LIMIT
    assert stream.next_seq == 18
    with pytest.raises(SSEProtocolError, match="64 KiB"):
        stream.encode(DeltaEvent(**common(18), text="x"))
    assert stream.next_seq == 18 and stream.delta_bytes == 65536
    stream.encode(ErrorEvent(**common(18), code="INTERNAL_ERROR", message="停止输出", retryable=False))
    stream.encode(DoneEvent(**common(19), status="PARTIAL", execution_result=done_result("INTERNAL_ERROR", "停止输出")))
    assert stream.done_encoded


def test_exact_sixteen_kib_frame_includes_event_data_and_blank_line():
    base = StatusEvent(**common(), stage="planning", message="x")
    overhead = len(encoder().encode(base)) - 1
    exact = StatusEvent(**common(), stage="planning", message="a" * (16384 - overhead))
    assert len(encoder().encode(exact)) == 16384
    stream = encoder()
    oversized = StatusEvent(**common(), stage="planning", message=exact.message + "x")
    with pytest.raises(SSEProtocolError, match="16 KiB"):
        stream.encode(oversized)
    assert stream.next_seq == 1 and stream.delta_bytes == 0
    assert len(stream.encode(exact)) == 16384


def test_json_escape_expansion_cannot_bypass_complete_frame_limit():
    temporary = encoder()
    start(temporary)
    overhead = len(temporary.encode(DeltaEvent(**common(2), text="x"))) - 1
    escaped, plain = divmod(16384 - overhead, 6)
    text = "\x00" * escaped + "a" * plain
    assert len(text.encode("utf-8")) < 4096
    stream = encoder()
    start(stream)
    with pytest.raises(SSEProtocolError, match="16 KiB"):
        stream.encode(DeltaEvent(**common(2), text=text + "a"))
    assert stream.next_seq == 2 and stream.delta_bytes == 0
    frame = stream.encode(DeltaEvent(**common(2), text=text))
    assert len(frame) == 16384
    assert decode(frame)[1]["text"] == text


def test_already_constructed_models_and_nested_results_are_revalidated():
    stream = encoder()
    start(stream)
    malformed = DeltaEvent.model_construct(**common(2), text="\ud800")
    with pytest.raises(ValidationError):
        stream.encode(malformed)
    assert stream.next_seq == 2
    stream.encode(DeltaEvent(**common(2), text="回答"))
    invalid_result = MockDoneResult.model_construct(**{**done_result().model_dump(), "prompt_tokens": "0"})
    invalid_done = DoneEvent.model_construct(**common(3), status="SUCCEEDED", execution_result=invalid_result)
    with pytest.raises(ValidationError):
        stream.encode(invalid_done)
    assert not stream.done_encoded and stream.next_seq == 3


def test_each_execution_has_independent_contiguous_sequence_and_no_shared_state():
    first = encoder()
    second = SSEEncoder(execution_id="802", conversation_id="701", request_id=REQUEST_ID)
    assert decode(start(first))[1]["seq"] == 1
    assert decode(second.encode(StatusEvent(**common(execution_id="802"), stage="planning", message="m")))[1]["seq"] == 1
    first.encode(DeltaEvent(**common(2), text="回答"))
    assert first.next_seq == 3 and second.next_seq == 2
    assert first.delta_bytes > 0 and second.delta_bytes == 0


@pytest.mark.parametrize("overrides", [{"seq": 2}, {"execution_id": "802"}, {"conversation_id": "702"},
                                      {"requestId": "11111111-1111-1111-1111-111111111111"}])
def test_wrong_binding_duplicate_or_skipped_seq_rejects_without_advancing(overrides):
    stream = encoder()
    with pytest.raises(SSEProtocolError):
        stream.encode(StatusEvent(**common(**overrides), stage="planning", message="m"))
    assert stream.next_seq == 1
    first = StatusEvent(**common(), stage="planning", message="m")
    stream.encode(first)
    with pytest.raises(SSEProtocolError):
        stream.encode(first)
    assert stream.next_seq == 2


def test_empty_sources_are_optional_but_must_precede_deltas():
    stream = encoder()
    start(stream)
    stream.encode(DeltaEvent(**common(2), text="回答"))
    with pytest.raises(SSEProtocolError):
        stream.encode(SourcesEvent(**common(3), items=()))
    stream.encode(StatusEvent(**common(3), stage="generating", message="仍在生成"))
    stream.encode(DoneEvent(**common(4), status="SUCCEEDED", execution_result=done_result()))


@pytest.mark.parametrize("items", [({"document_id": "1001"},), ("invented source",)])
def test_mock_cannot_fabricate_sources(items):
    with pytest.raises(ValidationError):
        SourcesEvent(**common(), items=items)


@pytest.mark.parametrize("code", get_args(ErrorCode))
def test_error_codes_use_frozen_global_set_without_new_codes(code):
    stream = encoder()
    error = ErrorEvent(**common(), code=code, message="脱敏提示", retryable=False)
    assert decode(stream.encode(error))[1]["code"] == code
    stream.encode(DoneEvent(**common(2), status="FAILED", execution_result=done_result(code, "脱敏提示")))
    assert stream.done_encoded


def test_error_code_whitelist_matches_api_section_11():
    content = (Path(__file__).resolve().parents[2] / "docs" / "API.md").read_text(encoding="utf-8")
    section = content.split("## 11. HTTP ")[1].split("## 12.")[0]
    expected = set()
    for row in section.splitlines():
        if re.match(r"^\| [0-9]", row):
            expected.update(re.findall(r"\b[A-Z][A-Z0-9_]+\b", row.split("|")[2]))
    expected.remove("OK")
    assert set(get_args(ErrorCode)) == expected


@pytest.mark.parametrize("code", ["OK", "BACKPRESSURE_TIMEOUT", "UNFROZEN_CODE", "INTERNAL_ERROR\nevent: done"])
def test_unapproved_or_injected_error_code_rejected(code):
    with pytest.raises(ValidationError):
        ErrorEvent(**common(), code=code, message="m", retryable=False)


@pytest.mark.parametrize("retryable", [None, 0, 1, "true"])
def test_retryable_is_required_explicit_boolean(retryable):
    with pytest.raises(ValidationError):
        ErrorEvent(**common(), code="INTERNAL_ERROR", message="m", retryable=retryable)


def test_retryable_has_no_automatic_default_or_retry_policy():
    with pytest.raises(ValidationError):
        ErrorEvent(**common(), code="INTERNAL_ERROR", message="m")
    for value in (True, False):
        event = ErrorEvent(**common(), code="INTERNAL_ERROR", message="m", retryable=value)
        assert decode(encoder().encode(event))[1]["retryable"] is value


@pytest.mark.parametrize("field,value", [
    ("model_provider", "fake"), ("model_name", "fake"), ("prompt_tokens", "0"), ("completion_tokens", 0),
    ("model_usage", ({"provider": "fake"},)), ("tool_calls", ({"tool_name": "fake"},)), ("resolved_context", {}),
    ("persisted", True), ("assistant_message_id", "999"), ("duration_ms", "0"), ("answer", "fake"),
])
def test_mock_done_rejects_fabricated_facts_usage_and_persistence(field, value):
    with pytest.raises(ValidationError):
        MockDoneResult.model_validate({**done_result().model_dump(), field: value})


def test_done_result_has_nine_required_fields_and_error_message_character_limit():
    schema = MockDoneResult.model_json_schema()
    assert len(schema["required"]) == 9
    assert schema["additionalProperties"] is False
    for field in schema["required"]:
        values = done_result().model_dump()
        del values[field]
        with pytest.raises(ValidationError):
            MockDoneResult.model_validate(values)
    assert len(done_result("INTERNAL_ERROR", "中" * 500).error_message) == 500
    with pytest.raises(ValidationError):
        done_result("INTERNAL_ERROR", "中" * 501)


@pytest.mark.parametrize("status", ["PARTIAL", "FAILED", "INTERRUPTED"])
def test_non_successful_done_requires_prior_matching_error(status):
    stream = encoder()
    start(stream)
    stream.encode(DeltaEvent(**common(2), text="部分文本"))
    with pytest.raises(SSEProtocolError):
        stream.encode(DoneEvent(**common(3), status=status, execution_result=done_result("INTERNAL_ERROR", "失败")))
    stream.encode(ErrorEvent(**common(3), code="INTERNAL_ERROR", message="失败", retryable=False))
    with pytest.raises(SSEProtocolError):
        stream.encode(DoneEvent(**common(4), status=status, execution_result=done_result("AGENT_TIMEOUT", "超时")))
    stream.encode(DoneEvent(**common(4), status=status, execution_result=done_result("INTERNAL_ERROR", "失败")))
    assert stream.done_encoded


@pytest.mark.parametrize("text", [None, " \r\n\t"])
def test_success_requires_effective_answer_not_only_a_done_or_whitespace(text):
    stream = encoder()
    start(stream)
    if text is not None:
        stream.encode(DeltaEvent(**common(2), text=text))
    with pytest.raises(SSEProtocolError):
        stream.encode(DoneEvent(**common(stream.next_seq), status="SUCCEEDED", execution_result=done_result()))


def test_error_cannot_be_followed_by_success_or_further_business_events():
    stream = encoder()
    start(stream)
    stream.encode(DeltaEvent(**common(2), text="回答"))
    stream.encode(ErrorEvent(**common(3), code="INTERNAL_ERROR", message="m", retryable=False))
    invalid = [DeltaEvent(**common(4), text="late"), StatusEvent(**common(4), stage="generating", message="late"),
               SourcesEvent(**common(4), items=()), ErrorEvent(**common(4), code="INTERNAL_ERROR", message="again", retryable=False),
               DoneEvent(**common(4), status="SUCCEEDED", execution_result=done_result())]
    for event in invalid:
        with pytest.raises(SSEProtocolError):
            stream.encode(event)
        assert stream.next_seq == 4


def test_done_is_encoded_once_and_eof_never_fabricates_success():
    stream = encoder()
    start(stream)
    with pytest.raises(SSEProtocolError):
        stream.require_encoded_done()
    assert not stream.done_encoded
    stream.encode(DeltaEvent(**common(2), text="回答"))
    stream.encode(DoneEvent(**common(3), status="SUCCEEDED", execution_result=done_result()))
    for event in [StatusEvent(**common(4), stage="generating", message="late"), DeltaEvent(**common(4), text="late"),
                  SourcesEvent(**common(4), items=()), ErrorEvent(**common(4), code="INTERNAL_ERROR", message="m", retryable=False),
                  DoneEvent(**common(4), status="SUCCEEDED", execution_result=done_result())]:
        with pytest.raises(SSEProtocolError):
            stream.encode(event)
    stream.require_encoded_done()


def test_heartbeat_is_comment_only_and_never_consumes_business_seq_or_text():
    stream = encoder()
    start(stream)
    for _ in range(3):
        assert encode_heartbeat() == b": heartbeat\n\n"
    assert stream.next_seq == 2 and stream.delta_bytes == 0 and not stream.done_encoded


def test_identical_inputs_produce_identical_bytes_and_no_payload_logging(caplog):
    first, second = encoder(), encoder()
    event = StatusEvent(**common(), stage="planning", message="private question and Grant")
    assert first.encode(event) == second.encode(event)
    assert event.message not in caplog.text
    assert event.message not in repr(event)
    assert b"id:" not in first.encode(StatusEvent(**common(2), stage="generating", message="m"))
