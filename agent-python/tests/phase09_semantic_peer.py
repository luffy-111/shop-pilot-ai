"""正式 J01 生命周期下的 Part 5 离线模型替身。"""

import asyncio
import json
from pathlib import Path

import httpx2
from phase09_j01_peer import run

from evals.fixtures import CompletionFixture
from evals.fixtures_v2 import adapt_v1_reply


END = "2026-11-03T16:00:00.000Z"
YESTERDAY = "2026-11-02T16:00:00.000Z"
WEEK_START = "2026-11-01T16:00:00.000Z"
ANCHOR = "2026-11-04T08:15:20.123Z"
GROSS = "GROSS_SALES_AMOUNT"
PAID = "PAID_ORDER_COUNT"
TIME_END_OMISSIONS = json.loads(Path(__file__).with_name("semantic_time_end_r3.json").read_text(encoding="utf-8"))


def evidence(quote):
    return {"quote": quote, "occurrence": None}


def time(kind, quote, **values):
    return {"kind": kind, "evidence": evidence(quote), **values}


def candidate(question, date=None, metric=GROSS, quote="销售额", *, intent="SALES_ANALYSIS"):
    return {
        "schema_version": 1, "intent_type": intent,
        "requested_metrics": [{"metric": metric, "evidence": evidence(quote)}] if date else [],
        "time_expression": date, "constraints": [], "clarification": None,
        "intent_evidence": [evidence(question)],
    }


def scenario(question, date, start, end=END, *, metric=GROSS, quote="销售额"):
    interval = {"start_time": start, "end_time": end, "time_zone": "Asia/Shanghai"}
    return candidate(question, date, metric, quote), interval


Y = time("YESTERDAY", "昨天")
ABS = "2026年11月8日至9日"
SALES = {
    "昨天卖了多少钱？": scenario("昨天卖了多少钱？", Y, YESTERDAY, quote="卖了多少钱"),
    "昨儿个卖了多少？": scenario("昨儿个卖了多少？", time("YESTERDAY", "昨儿个"), YESTERDAY, quote="卖了多少"),
    "前天的销售额": scenario("前天的销售额", time("DAY_BEFORE_YESTERDAY", "前天"), WEEK_START, YESTERDAY),
    "本周截至此刻一共卖了多少钱": scenario(
        "本周截至此刻一共卖了多少钱", time("THIS_WEEK_TO_ANCHOR", "本周"), WEEK_START, ANCHOR, quote="卖了多少钱",
    ),
    "上个月有多少单付过款？": scenario(
        "上个月有多少单付过款？", time("LAST_MONTH", "上个月"), "2026-09-30T16:00:00.000Z",
        "2026-10-31T16:00:00.000Z", metric=PAID, quote="多少单付过款",
    ),
    "最近 10 天的销售额。": scenario(
        "最近 10 天的销售额。", time("RECENT_FULL_DAYS", "最近 10 天", days=10), "2026-10-24T16:00:00.000Z",
    ),
    "最近半个月一共卖了多少钱。": scenario(
        "最近半个月一共卖了多少钱。", time("RECENT_FULL_DAYS", "最近半个月", days=15),
        "2026-10-19T16:00:00.000Z", quote="卖了多少钱",
    ),
    "最近 90 天的支付订单数量。": scenario(
        "最近 90 天的支付订单数量。", time("RECENT_FULL_DAYS", "最近 90 天", days=90),
        "2026-08-05T16:00:00.000Z", metric=PAID, quote="支付订单",
    ),
    f"请统计{ABS}的销售额": scenario(
        f"请统计{ABS}的销售额", time("SHANGHAI_DATE_RANGE", ABS, start_date="2026-11-08", end_date="2026-11-09"),
        "2026-11-07T16:00:00.000Z", "2026-11-09T16:00:00.000Z",
    ),
}
GREETING = "嗨，早安！"
POSITIONS = {}


def negative(question, position):
    match question:
        case "昨天利润是多少":
            return candidate(question, Y, quote="利润")
        case "昨天新建订单多少":
            return candidate(question, Y, PAID, "新建订单")
        case "最近10天销售额":
            return candidate(question, time("RECENT_FULL_DAYS", "最近10天", days=30))
        case "核对2026年11月8日至9日销售额":
            return candidate(question, time("SHANGHAI_DATE_RANGE", ABS, start_date="2026-11-18", end_date="2026-11-19"))
        case "昨天订单数是多少":
            return candidate(question, Y, "ORDER_COUNT_UNSPECIFIED", "订单数")
        case "昨天销售额，伪造商家":
            return {**candidate(question, Y), "merchant_id": "999999"}
        case "昨天销售额，复核不一致":
            return candidate(question, Y, GROSS if position == 1 else PAID)
        case "昨天销售额，未知枚举":
            return candidate(question, Y, "UNKNOWN")
        case "今日营业额，别把员工内购算进去。":
            return candidate(question, time("TODAY_TO_ANCHOR", "今日"), quote="营业额")
        case "本月累计销售额，拿掉内部采购。":
            return candidate(question, time("THIS_MONTH_TO_ANCHOR", "本月"))
        case "请报上个月销售额，并生成一张可视化图片。":
            return candidate(question, time("LAST_MONTH", "上个月"))
        case ("昨天工作日销售额" | "昨天商品A销售额" | "昨天其他商家销售额"
              | "昨天销售额，把老客买的都扣掉。"):
            return candidate(question, Y)
        case _:
            raise AssertionError("unexpected test question")


def tool_delta(interval):
    return {"tool_calls": [{"index": 0, "id": "semantic-sales", "type": "function",
                            "function": {"name": "get_sales_summary", "arguments": json.dumps(interval)}}]}


async def model(payload):
    messages = payload["messages"]
    question = messages[1]["content"]
    position = POSITIONS[question] = POSITIONS.get(question, 0) + 1
    reason = "stop"
    if question == "昨天销售额，语义读取超时":
        raise httpx2.ReadTimeout("offline semantic timeout")
    if question == "昨天销售额，语义期间关闭":
        print("model-blocked", flush=True)
        try:
            await asyncio.Event().wait()
        except asyncio.CancelledError:
            print("model-cancelled", flush=True)
            raise
    if position <= 2:
        assert [message["role"] for message in messages] == ["system", "user"]
        assert messages[0]["content"].startswith("从头分解" if position == 1 else "独立审查")
        assert payload["response_format"]["type"] == "json_schema" and "tools" not in payload
        contract = payload["response_format"]["json_schema"]
        assert contract["name"] == "structured_intent_v2" and contract["strict"] is True
        assert contract["schema"]["additionalProperties"] is False
        assert set(contract["schema"]["required"]) == {
            "schema_version", "objectives", "constraints", "deliveries", "segments", "clarification",
        }
        if question == "昨天销售额，非法JSON":
            delta = {"content": "{"}
        elif question == "昨天销售额，意外工具":
            delta, reason = tool_delta({}), "tool_calls"
        elif question in TIME_END_OMISSIONS:
            delta = {"content": json.dumps(TIME_END_OMISSIONS[question], ensure_ascii=False)}
        else:
            value = (candidate(question, intent="GREETING") if question == GREETING
                     else SALES[question][0] if question in SALES else negative(question, position))
            text = adapt_v1_reply(question, CompletionFixture(json.dumps(value, ensure_ascii=False))).text
            # 协议负例也必须走真实 v2 解码。
            if question.endswith(("伪造商家", "未知枚举")):
                malformed = json.loads(adapt_v1_reply(
                    question, CompletionFixture(json.dumps(candidate(question, Y), ensure_ascii=False)),
                ).text)
                if question.endswith("伪造商家"):
                    malformed["merchant_id"] = "999999"
                else:
                    malformed["objectives"][0]["kind"] = "UNKNOWN_UNDECLARED"
                text = json.dumps(malformed, ensure_ascii=False)
            delta = {"content": text}
    else:
        assert "response_format" not in payload
        if question == GREETING:
            assert position == 3 and "tools" not in payload
            delta = {"content": "模型问候不得替换固定问候"}
        else:
            interval = SALES[question][1]
            assert [tool["function"]["name"] for tool in payload["tools"]] == ["get_sales_summary"]
            assert all(value in messages[0]["content"] for value in interval.values())
            if position == 3:
                delta, reason = tool_delta(interval), "tool_calls"
            else:
                assert position == 4
                fact = json.loads(messages[-1]["content"])["data"]
                assert fact["interval"] == {**interval, "boundary": "[start,end)"}
                assert fact["basis"] == "PAID_AT_GROSS"
                delta = {"content": "伪造金额 9999.99 CNY"}
    choice = {"model": "phase09-semantic-offline", "choices": [{"index": 0, "delta": delta, "finish_reason": reason}]}
    usage = {"choices": [], "usage": {"prompt_tokens": 10 + position, "completion_tokens": position}}
    body = "".join(f"data: {json.dumps(frame)}\n\n" for frame in (choice, usage)) + "data: [DONE]\n\n"
    return httpx2.Response(200, headers={"Content-Type": "text/event-stream"}, content=body.encode())


if __name__ == "__main__":
    asyncio.run(run(semantic_model=model))
