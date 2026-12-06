"""用确定性模型替身启动正式 J01，P01、许可和 P02 保留真实回环 HTTP。"""

import asyncio
import json
import os
from datetime import datetime, time, timedelta, timezone

import httpx2

from phase09_j01_peer import YESTERDAY, run
from app.transport.sse_encoder import ContextDoneEvent, SSEEncoder
from app.workers import agent_worker


ROOT = "昨天的销售额是多少？"
FOLLOW = "那前天呢？"
SWITCH = "不对，只查支付订单数"
RECHECK = "按刚才的口径再查一次"
RECENT = "那最近七天呢？"
CLARIFY = "帮我查一下销售额"
PREVIOUS_DAY = {**YESTERDAY, "start_time": "2026-11-01T16:00:00.000Z", "end_time": YESTERDAY["start_time"]}
# 联验日期固定在 2026 年，上海全年使用 UTC+08:00。
SHANGHAI = timezone(timedelta(hours=8))
PERIODS = {"昨天": ("YESTERDAY", 1, 0), "前天": ("DAY_BEFORE_YESTERDAY", 2, 1), "最近七天": ("RECENT_FULL_DAYS", 7, 0)}
SUPPORTED_REVIEW = {"verdict": "SUPPORTED", "fields": []}


def _evidence(quote):
    return {"quote": quote, "occurrence": None}


def _interval(date, anchor):
    _, start_days, end_days = PERIODS[date]
    today = datetime.fromisoformat(anchor).astimezone(SHANGHAI).date()

    def midnight(days):
        local = datetime.combine(today - timedelta(days=days), time.min, SHANGHAI)
        return local.astimezone(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")

    return {"start_time": midnight(start_days), "end_time": midnight(end_days), "time_zone": "Asia/Shanghai"}


class HistoryModel:
    """只提供模型响应并记录真实 Worker 的输入和输出。故障只施加在负向用例。"""

    def __init__(self):
        self.released = asyncio.Event()
        self.reset("normal")

    def reset(self, mode):
        self.released.clear()
        self.mode = mode
        self.audit = {"stages": [], "evidence": None, "wireFault": None, "source": None}
        self.user_input = None
        self.interpreted = None
        self.interval = None

    def control(self, command):
        if command == "audit":
            return self.audit
        if command == "release":
            self.released.set()
            return "released"
        prefix, mode = command.split(" ", 1)
        assert prefix == "scenario" and mode in {
            "normal", "conflict", "missing-usage", "interpret-budget", "review-budget", "hold-permit",
            "metric-evidence", "time-evidence", "mixed-time-evidence", "missing-evidence", "foreign-receipt",
        }
        self.reset(mode)
        return mode

    def candidate(self, question):
        prefix, date, label = {
            ROOT: (None, "昨天", "销售额"),
            FOLLOW: ("那", "前天", None),
            RECENT: ("那", "最近七天", None),
            SWITCH: ("不对，只查", None, "支付订单数"),
            RECHECK: (RECHECK, None, None),
            CLARIFY: (None, None, "销售额"),
        }[question.rstrip("。")]
        value = {"intent": "BUSINESS_ANALYTICS", "relation": "CONTINUE" if prefix else "INDEPENDENT",
                 "relation_evidence": _evidence(prefix) if prefix else None, "metric": _evidence(label) if label else None,
                 "time": _evidence(date) if date else None, "has_other_conditions": False, "negated_time": None}
        return value, date

    async def complete(self, payload):
        messages = payload["messages"]
        content = messages[1]["content"]
        if "response_format" in payload:
            stage = messages[0]["content"].split(" ", 1)[0]
            request = json.loads(content)
            question, projection = request["question"], request["trusted"]
            source = projection["source"]
            assert set(projection) == {"anchor", "source"}
            if source is not None:
                assert set(source) == {"metrics", "basis", "interval"}
            self.audit["anchor"] = projection["anchor"]
            observed = {"stage": stage}
            if stage == "INTERPRET":
                self.user_input = request
                candidate, date = self.candidate(question)
                self.interpreted = candidate
                observed["candidate"] = candidate
                if date is not None:
                    self.interval = _interval(date, projection["anchor"])
                elif source is not None:
                    self.interval = source["interval"]
                result = candidate
            else:
                assert stage == "REVIEW" and request.pop("candidate") == self.interpreted
                assert request == self.user_input
                self.audit["sameInput"] = True
                result = {"verdict": "CONFLICT", "fields": ["time"]} if self.mode == "conflict" else SUPPORTED_REVIEW
                observed["review"] = result
            delta, reason = {"content": json.dumps(result)}, "stop"
            tokens = (None if self.mode == "missing-usage" else
                      1025 if self.mode == stage.lower() + "-budget" else 320)
            self.audit["stages"].append({**observed, "prompt_tokens": tokens})
        else:
            tokens = 320
            self.audit["stages"].append({"stage": "AGENT", "prompt_tokens": tokens})
            if self.mode == "hold-permit":
                await asyncio.wait_for(self.released.wait(), timeout=12)
            assert self.interval is not None
            facts = [json.loads(item["content"])["data"] for item in messages if item["role"] == "tool"]
            if facts:
                fact, = facts
                assert fact["interval"] == {**self.interval, "boundary": "[start,end)"}
                assert fact["basis"] == "PAID_AT_GROSS"
                delta, reason = {"content": "模型伪造金额 999.99 CNY"}, "stop"
            else:
                assert all(value in messages[0]["content"] for value in self.interval.values())
                delta = {"tool_calls": [{"index": 0, "id": "p11-root" if content == ROOT else "p11-history",
                                        "type": "function", "function": {
                                            "name": "get_sales_summary", "arguments": json.dumps(self.interval)}}]}
                reason = "tool_calls"
        event = {"model": "phase11-fixture", "choices": [{"index": 0, "delta": delta, "finish_reason": reason}]}
        usage = [] if tokens is None else [{"choices": [], "usage": {"prompt_tokens": tokens, "completion_tokens": 12}}]
        wire = "".join(f"data: {json.dumps(item)}\n\n" for item in (event, *usage)) + "data: [DONE]\n\n"
        return httpx2.Response(200, headers={"Content-Type": "text/event-stream"}, content=wire.encode())

    def observe_wire(self):
        encode = SSEEncoder.encode

        def observe(encoder, event):
            frame = encode(encoder, event)
            if not isinstance(event, ContextDoneEvent) or event.status != "SUCCEEDED":
                return frame
            prefix = b"event: done\ndata: "
            assert frame.startswith(prefix)
            payload = json.loads(frame[len(prefix):])
            decision = payload["context_decision"]
            self.audit["evidence"] = decision.copy()
            if self.mode == "metric-evidence":
                decision["metric"] = "PAID_ORDER_COUNT"
            elif self.mode == "time-evidence":
                decision.update(PREVIOUS_DAY)
            elif self.mode == "mixed-time-evidence":
                decision["end_time"] = YESTERDAY["end_time"]
                self.audit["mixed_interval"] = {key: decision[key] for key in ("start_time", "end_time")}
            elif self.mode == "missing-evidence":
                payload["context_decision"] = None
            elif self.mode == "foreign-receipt":
                payload["execution_result"]["tool_calls"][0]["tool_call_id"] = "p11-root"
            else:
                return frame
            self.audit["wireFault"] = self.mode
            return prefix + json.dumps(payload, separators=(",", ":")).encode() + b"\n\n"

        SSEEncoder.encode = observe


async def model(payload):
    messages = payload["messages"]
    if "response_format" in payload:
        request = json.loads(messages[-1]["content"])
        question = request["question"]
        projection = request["trusted"]
        answer = question == "昨天"
        assert answer or question == "帮我查一下销售额。"
        assert projection["anchor"] == "2026-11-04T08:15:20.123Z"
        existing = projection.get("answer")
        if answer:
            assert existing["missing"] == ["TIME_RANGE"]
            assert existing["confirmed"]["metrics"] == ["GROSS_SALES_AMOUNT"]
        else:
            assert existing is None
        candidate = {
            "intent": "BUSINESS_ANALYTICS", "relation": "CONTINUE" if answer else "INDEPENDENT",
            "relation_evidence": None, "has_other_conditions": False, "negated_time": None,
            "metric": None if answer else _evidence("销售额"),
            "time": _evidence("昨天") if answer else None,
        }
        result = candidate
        if messages[0]["content"].startswith("REVIEW "):
            assert request["candidate"] == candidate
            result = SUPPORTED_REVIEW
        delta, reason = {"content": json.dumps(result)}, "stop"
    else:
        assert messages[1]["content"] == "昨天"
        facts = [json.loads(item["content"])["data"] for item in messages if item["role"] == "tool"]
        if facts:
            fact, = facts
            assert fact["interval"] == {**YESTERDAY, "boundary": "[start,end)"}
            assert fact["sales_amount"] == "7.25" and fact["basis"] == "PAID_AT_GROSS"
            delta, reason = {"content": "模型伪造金额 999.99 CNY"}, "stop"
        else:
            delta = {"tool_calls": [{"index": 0, "id": "p11-sales", "type": "function",
                                    "function": {"name": "get_sales_summary", "arguments": json.dumps(YESTERDAY)}}]}
            reason = "tool_calls"
    event = {"model": "phase11-fixture", "choices": [{"index": 0, "delta": delta, "finish_reason": reason}]}
    usage = {"choices": [], "usage": {"prompt_tokens": 6, "completion_tokens": 2}}
    wire = f"data: {json.dumps(event)}\n\ndata: {json.dumps(usage)}\n\ndata: [DONE]\n\n"
    return httpx2.Response(200, headers={"Content-Type": "text/event-stream"}, content=wire.encode())


if __name__ == "__main__":
    os.environ["J01_CONTEXT_ENABLED"] = "true"

    async def start():
        if os.environ.get("SHOPPILOT_PHASE11_STAGE2B") == "1":
            fixture = HistoryModel()
            fixture.observe_wire()
            original = agent_worker.evaluate_turn

            async def evaluate(current, turn, session, **options):
                result = await original(current, turn, session, **options)
                source = turn.binding.eligible_source
                fixture.audit["source"] = source.model_dump(mode="json") if source is not None else None
                return result

            agent_worker.evaluate_turn = evaluate
            try:
                await run(semantic_model=fixture.complete, control=fixture.control, model_limit=320)
            finally:
                agent_worker.evaluate_turn = original
        else:
            await run(semantic_model=model)

    asyncio.run(start())
