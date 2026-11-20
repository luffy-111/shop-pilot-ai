"""仅供真实集成验收：凭据走 stdin/环境，不增加生产 HTTP 路由。"""

import asyncio
import json
import os
import sys

from app.main import app
from app.clients.p01_client import P01Rejected
from app.schemas import P01Request


async def run(command):
    observed = []
    async with app.router.lifespan_context(app):
        production = app.state.p01_client
        client = production._client
        assert not client.is_closed

        async def observe(response):
            await response.aread()
            payload = response.json()
            serialized = json.dumps(payload, ensure_ascii=False)
            secrets = [command["grant"], *command.get("scan_secrets", [])]
            secrets += [os.environ["PYTHON_TO_JAVA_SERVICE_KEY"], os.environ["JAVA_TO_PYTHON_SERVICE_KEY"]]
            if any(secret and secret in serialized for secret in secrets):
                raise AssertionError("Sensitive value in HTTP response")
            if any(name in serialized for name in ["StoredGrant", "loginDigest", "login_snapshot", "redis_key"]):
                raise AssertionError("Sensitive internal structure in HTTP response")
            observed.append({"status": response.status_code, "envelope": payload,
                             "response_request_id": response.headers.get("X-Request-ID")})

        client.event_hooks["response"].append(observe)
        if command["mode"] == "production":
            try:
                context = await production.fetch_context(
                    P01Request.model_validate(command["body"]), grant=command["grant"], request_id=command["request_id"]
                )
                assert context.model_dump() == observed[0]["envelope"]["data"]
            except P01Rejected as failure:
                assert observed[0]["status"] == failure.status_code
                assert observed[0]["envelope"]["code"] == failure.code
        else:
            assert command["mode"] == "raw"
            headers = {
                "Content-Type": "application/json",
                "X-Service-Key": app.state.internal_auth.python_to_java_credential(),
                "X-Execution-Grant": command["grant"], "X-Request-ID": command["request_id"],
            }
            for name in command.get("drop_headers", []):
                del headers[name]
            if command.get("wrong_service_key"):
                headers["X-Service-Key"] = "incorrect-test-service-key"
            await client.post("/internal/v1/agent/context", headers=headers, json=command["body"], follow_redirects=False)
        assert len(observed) == 1
    assert client.is_closed
    assert not hasattr(app.state, "p01_client")
    return {**observed[0], "requests": len(observed), "lifespan_closed": True, "mode": command["mode"]}


if __name__ == "__main__":
    sys.stdin.reconfigure(encoding="utf-8")
    sys.stdout.reconfigure(encoding="utf-8")
    try:
        result = asyncio.run(run(json.load(sys.stdin)))
        print(json.dumps({"ok": True, **result}, ensure_ascii=False))
    except Exception as failure:
        # 不输出异常 message、输入、请求头或响应正文。
        print(json.dumps({"ok": False, "failure_type": type(failure).__name__}))
        sys.exit(1)
