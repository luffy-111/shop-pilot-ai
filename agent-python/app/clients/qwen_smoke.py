"""显式运行的付费千问冒烟测试，仅发送固定合成样本。"""

import argparse
import asyncio
import json
from dataclasses import replace

from app.clients.qwen_provider import Completion, ProviderError, QwenProvider
from app.core.llm_settings import LLMSettings
from app.core.settings import ConfigurationError


def _print_result(label: str, result: Completion, settings: LLMSettings) -> None:
    print(json.dumps({
        "case": label,
        "model": result.model.replace(settings.api_key, "[redacted]"),
        "finish_reason": result.finish_reason,
        "first_token_ms": round(result.first_token_seconds * 1000, 1),
        "elapsed_ms": round(result.elapsed_seconds * 1000, 1),
        "prompt_tokens": result.usage.prompt_tokens,
        "completion_tokens": result.usage.completion_tokens,
        "tool_call_count": len(result.tool_calls),
    }, ensure_ascii=False))


async def _run(settings: LLMSettings) -> int:
    settings = replace(settings, max_output_tokens=min(settings.max_output_tokens, 512))
    async with QwenProvider(settings) as provider:
        text_result = await provider.complete(
            [{"role": "user", "content": "Reply with OK only. This is a synthetic smoke test."}],
            remaining_seconds=60,
        )
        _print_result("text", text_result, settings)
        tool_result = await provider.complete(
            [{"role": "user", "content": "Call smoke_echo with the text SYNTHETIC_TEST. Do not answer in prose."}],
            remaining_seconds=60,
            tools=[{"type": "function", "function": {
                "name": "smoke_echo", "description": "Synthetic test marker. No side effects.",
                "parameters": {"type": "object", "required": ["text"], "additionalProperties": False,
                               "properties": {"text": {"type": "string", "enum": ["SYNTHETIC_TEST"]}}},
            }}],
        )
        _print_result("tool", tool_result, settings)
        if (tool_result.finish_reason != "tool_calls" or len(tool_result.tool_calls) != 1
                or tool_result.tool_calls[0].name != "smoke_echo"
                or json.loads(tool_result.tool_calls[0].arguments) != {"text": "SYNTHETIC_TEST"}):
            print("Smoke test did not receive the expected synthetic tool call.")
            return 1
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Run up to two paid Qwen calls using synthetic data.")
    parser.add_argument("--live", action="store_true", help="Explicitly enable the paid smoke test.")
    if not parser.parse_args().live:
        parser.error("--live is required to issue paid requests")
    try:
        return asyncio.run(_run(LLMSettings.from_env()))
    except (ConfigurationError, ProviderError) as error:
        print(str(error))
        return 1
    except KeyboardInterrupt:
        print("Smoke test cancelled.")
        return 130


if __name__ == "__main__":
    raise SystemExit(main())
