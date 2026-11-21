"""仅供 Java 隔离测试夹具启动真实 Worker。默认使用无网络的模型替身。"""

import asyncio
import json
import logging
import os
import sys
from dataclasses import asdict
from typing import Annotated
from urllib.parse import urlsplit

import httpx
import httpx2
from pydantic import Field, ValidationError

from app.clients.p01_client import P01Client, P01Rejected, P01Uncertain
from app.clients.p02_client import P02Client
from app.clients.qwen_provider import CleanupStatus, ProviderError, QwenProvider
from app.core.internal_auth import InternalServiceAuth
from app.core.llm_settings import LLMSettings
from app.core.settings import ConfigurationError, Settings
from app.execution.execution_registry import ExecutionRegistry
from app.schemas import P01Request, PositiveId, RequestId, StrictModel
from app.workers.agent_worker import AgentWorker, AgentWorkerError
from app.workers.sales_summary_tool import SALES_TOOL_NAME, sales_answer


QUESTION = "请统计 2026 年 11 月 2 日至 3 日的销售额。"
INTERVAL = {
    "start_time": "2026-11-01T16:00:00.000Z",
    "end_time": "2026-11-03T16:00:00.000Z",
    "time_zone": "Asia/Shanghai",
}
_P01_PATH = "/internal/v1/agent/context"
_P02_PATH = "/internal/v1/tools/sales-summary"
_P01_SECONDS = 10
_LIVE_FLAG = "SHOPPILOT_PHASE08_ALLOW_LIVE"


class RunInput(StrictModel):
    grant: Annotated[str, Field(pattern=r"^[A-Za-z0-9_-]{43}$", repr=False)]
    execution_id: PositiveId
    conversation_id: PositiveId
    request_id: RequestId


class Refused(RuntimeError):
    """原因只取 Runner 自身定义的固定代码。"""


class RequestBudget:
    def __init__(self, java_origin: str) -> None:
        self.java_origin = java_origin
        self.counts = {"p01": 0, "qwen": 0, "p02": 0}
        self.blocked = False

    def take(self, key: str, limit: int, allowed: bool) -> None:
        if self.blocked or not allowed or self.counts[key] >= limit:
            self.blocked = True
            raise Refused("REQUEST_GUARD")
        self.counts[key] += 1

    async def java(self, request: httpx.Request) -> None:
        target = str(request.url)
        if target == self.java_origin + _P01_PATH:
            self.take("p01", 1, request.method == "POST")
        else:
            self.take("p02", 1, request.method == "POST" and target == self.java_origin + _P02_PATH
                      and self.counts["p01"] == 1 and self.counts["qwen"] >= 1)


class CountedModelTransport(httpx2.AsyncBaseTransport):
    def __init__(self, transport: httpx2.AsyncBaseTransport, budget: RequestBudget,
                 endpoint: str, private: tuple[str, ...]) -> None:
        self.transport = transport
        self.budget = budget
        self.endpoint = endpoint
        self.private = tuple(value.encode() for value in private)

    async def handle_async_request(self, request: httpx2.Request) -> httpx2.Response:
        body_and_headers = (request.content, *(value for _, value in request.headers.raw))
        safe = not any(value in data for value in self.private for data in body_and_headers)
        self.budget.take("qwen", 2, safe and request.method == "POST" and str(request.url) == self.endpoint
                         and self.budget.counts["p01"] == 1)
        return await self.transport.handle_async_request(request)

    async def aclose(self) -> None:
        await self.transport.aclose()


class ObservedQwen(QwenProvider):
    def __init__(self, settings, transport, usage):
        super().__init__(settings, transport=transport)
        self.usage = usage

    async def complete(self, *args, **kwargs):
        try:
            completion = await super().complete(*args, **kwargs)
        except ProviderError as failure:
            self.usage.append(asdict(failure.usage))
            raise
        self.usage.append(asdict(completion.usage))
        return completion


def _fixture_model(request: httpx2.Request) -> httpx2.Response:
    messages = json.loads(request.content)["messages"]
    if messages[-1]["role"] == "tool":
        delta = {"content": json.loads(messages[-1]["content"])["answer"]}
        reason = "stop"
    else:
        delta = {"tool_calls": [{
            "index": 0, "type": "function", "id": "phase08-sales",
            "function": {"name": SALES_TOOL_NAME, "arguments": json.dumps(INTERVAL)},
        }]}
        reason = "tool_calls"
    event = {"model": "phase08-fixture", "choices": [{"index": 0, "delta": delta, "finish_reason": reason}]}
    payload = f"data: {json.dumps(event)}\n\ndata: [DONE]\n\n"
    return httpx2.Response(200, headers={"Content-Type": "text/event-stream"}, content=payload.encode())


def _verified_result(result) -> dict:
    if result.model_calls != 2 or not result.sales_verified or len(result.tool_calls) != 1:
        raise Refused("UNVERIFIED_RESULT")
    record = result.tool_calls[0]
    summary = record.result
    if (record.tool_name != SALES_TOOL_NAME or summary is None or record.arguments is None or record.error_code
            or record.arguments.model_dump(exclude={"tool_call_id"}) != INTERVAL
            or summary.interval.model_dump() != {**INTERVAL, "boundary": "[start,end)"}
            or (summary.currency, summary.basis, summary.sales_amount, summary.paid_order_count, summary.has_data)
            != ("CNY", "PAID_AT_GROSS", "12.50", "1", True)
            or [(row.business_date, row.sales_amount, row.paid_order_count) for row in summary.daily]
            != [("2026-11-02", "12.50", "1"), ("2026-11-03", "0.00", "0")]):
        raise Refused("UNVERIFIED_RESULT")
    canonical = sales_answer(summary)
    if result.answer not in {canonical, "统计结果如下：\n" + canonical}:
        raise Refused("UNVERIFIED_RESULT")
    # 工具 ID 和原始模型内容均由上游控制，证据仅留固定工具名和已核对的业务事实。
    return {"tool": record.tool_name, "sales": summary.model_dump(), "answer": result.answer}


async def run(command: RunInput, settings: Settings, model_settings: LLMSettings, *, live: bool = False,
              java_transport: httpx.AsyncBaseTransport | None = None,
              model_transport: httpx2.AsyncBaseTransport | None = None) -> dict:
    if live and (model_transport is not None or _model_settings(["--live"]) != model_settings):
        raise Refused("LIVE_OPT_IN_REQUIRED")
    origin = settings.java_internal_base_url.rstrip("/")
    uri = urlsplit(origin)
    if uri.scheme != "http" or uri.hostname != "127.0.0.1" or not uri.port:
        raise Refused("JAVA_TARGET")
    authentication = InternalServiceAuth(settings)
    registry = ExecutionRegistry()
    budget = RequestBudget(origin)
    providers = []
    report = {
        "mode": "live" if live else "fixture", "p01_verified": False, "counts": budget.counts, "usage": [],
        "java_client_closed": False, "model_cleanup": "not_started",
    }

    def create_provider():
        model = model_transport
        if model is None:
            model = (httpx2.AsyncHTTPTransport(retries=0, trust_env=False) if live
                     else httpx2.MockTransport(_fixture_model))
        transport = CountedModelTransport(
            model, budget, model_settings.base_url.rstrip("/") + "/chat/completions",
            (command.grant, command.request_id, settings.python_to_java_service_key, settings.java_to_python_service_key),
        )
        provider = ObservedQwen(model_settings, transport, report["usage"])
        providers.append(provider)
        return provider

    result = None
    client = httpx.AsyncClient(
        base_url=origin, trust_env=False, follow_redirects=False,
        timeout=httpx.Timeout(_P01_SECONDS),
        event_hooks={"request": [budget.java]},
        transport=java_transport or httpx.AsyncHTTPTransport(retries=0, trust_env=False),
    )
    try:
        reservation = await registry.reserve(command.execution_id)

        async def execute():
            nonlocal result
            lease = await registry.begin_p01(reservation)
            try:
                async with asyncio.timeout(_P01_SECONDS):
                    context = await P01Client(client, authentication).fetch_context(
                        P01Request(purpose="CHAT", execution_id=command.execution_id,
                                   conversation_id=command.conversation_id),
                        grant=command.grant, request_id=command.request_id,
                    )
                if context.question != QUESTION:
                    raise Refused("UNEXPECTED_FIXTURE_QUESTION")
            except P01Rejected:
                await registry.p01_rejected(reservation)
                raise
            except BaseException:
                await registry.p01_uncertain(reservation)
                raise
            finally:
                await registry.confirm_closed(lease)
            await registry.start_running(reservation, context)
            report["p01_verified"] = True
            worker = AgentWorker(create_provider, P02Client(client, authentication), registry)
            result = await worker.run(reservation, context, grant=command.grant)

        await (await registry.start_task(reservation, execute))
    except P01Rejected:
        report["error"] = "P01_REJECTED"
    except P01Uncertain:
        report["error"] = "P01_UNCERTAIN"
    except TimeoutError:
        report["error"] = "P01_TIMEOUT"
    except AgentWorkerError as failure:
        report["error"] = failure.code
    except Refused as failure:
        report["error"] = str(failure)
    except Exception:
        report["error"] = "RUNNER_FAILURE"
    finally:
        try:
            report["registry"] = asdict(await registry.shutdown())
            if providers:
                report["model_cleanup"] = providers[0].cleanup_status.value
        finally:
            try:
                async with asyncio.timeout(5):
                    await client.aclose()
                report["java_client_closed"] = True
            except Exception:
                report.setdefault("error", "JAVA_CLEANUP_UNCONFIRMED")

    if budget.blocked:
        report["error"] = "REQUEST_GUARD"
    if "error" not in report:
        if (budget.counts != {"p01": 1, "qwen": 2, "p02": 1}
                or report["model_cleanup"] != CleanupStatus.CLOSED.value
                or any(report["registry"][key] for key in ("pending_tasks", "active_slots", "unconfirmed_resources"))):
            report["error"] = "INCOMPLETE_RUN"
        else:
            try:
                report.update(_verified_result(result))
            except Refused as failure:
                report["error"] = str(failure)
    return report


def _model_settings(args: list[str]) -> LLMSettings:
    if not args:
        return LLMSettings(api_key="phase08-offline-fixture")
    if args != ["--live"] or os.getenv(_LIVE_FLAG) != "1" or "CI" in os.environ:
        raise Refused("LIVE_OPT_IN_REQUIRED")
    settings = LLMSettings.from_env()
    if (settings.model != LLMSettings.model or settings.base_url.rstrip("/") != LLMSettings.base_url
            or settings.max_output_tokens > 512):
        raise Refused("LIVE_MODEL_TARGET")
    return settings


def main() -> int:
    logging.disable(logging.CRITICAL)
    sys.stdout.reconfigure(encoding="utf-8")
    try:
        args = sys.argv[1:]
        model = _model_settings(args)
        settings = Settings.from_env()
        raw = sys.stdin.buffer.read(4097)
        if len(raw) > 4096:
            raise Refused("INPUT_TOO_LARGE")
        command = RunInput.model_validate_json(raw)
        report = asyncio.run(run(command, settings, model, live=bool(args)))
        payload = json.dumps(report, ensure_ascii=False)
        for secret in (command.grant, settings.python_to_java_service_key, settings.java_to_python_service_key,
                       model.api_key):
            if secret in payload:
                raise Refused("REPORT_REDACTED")
    except (ConfigurationError, ValidationError):
        payload = '{"error":"INVALID_CONFIGURATION_OR_INPUT"}'
    except Refused as failure:
        payload = json.dumps({"error": str(failure)})
    except (KeyboardInterrupt, asyncio.CancelledError):
        payload = '{"error":"CANCELLED","cleanup":"unconfirmed"}'
    except Exception:
        payload = '{"error":"RUNNER_FAILURE","cleanup":"unconfirmed"}'
    print(payload)
    return 1 if "error" in json.loads(payload) else 0


if __name__ == "__main__":
    sys.exit(main())
