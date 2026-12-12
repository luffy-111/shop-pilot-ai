"""模型配置只由独立 Provider 的调用方显式加载。"""

import os
import re
from dataclasses import dataclass, field
from typing import Literal, Mapping
from urllib.parse import urlsplit

from app.core.settings import ConfigurationError


SupportedProvider = Literal["qwen", "deepseek"]
PROVIDER_DEFAULTS: dict[SupportedProvider, tuple[str, str]] = {
    "qwen": ("https://maas.qianwenaiapi.com/compatible-mode/v1", "qwen3.7-plus"),
    "deepseek": ("https://api.deepseek.com", "deepseek-flash"),
}


@dataclass(frozen=True)
class LLMSettings:
    api_key: str = field(repr=False)
    base_url: str = "https://maas.qianwenaiapi.com/compatible-mode/v1"
    model: str = "qwen3.7-plus"
    enable_thinking: bool | None = None
    max_output_tokens: int = 512
    thinking_budget: int | None = None
    provider: SupportedProvider = "qwen"

    def __post_init__(self) -> None:
        if self.provider not in ("qwen", "deepseek"):
            raise ConfigurationError("LLM_PROVIDER must be qwen or deepseek")
        if not self.api_key or any(not 33 <= ord(char) <= 126 for char in self.api_key):
            raise ConfigurationError("LLM_API_KEY must be a nonempty credential without whitespace")
        try:
            url = urlsplit(self.base_url)
            valid = (
                url.scheme == "https" and bool(url.hostname) and url.port != 0
                and url.username is None and url.password is None
                and not any(char.isspace() or ord(char) < 32 or char in "?#\\" for char in self.base_url)
            )
        except ValueError:
            valid = False
        if not valid:
            raise ConfigurationError("LLM_BASE_URL must be a trusted HTTPS endpoint without credentials, query or fragment")
        if not self.model or self.model.isspace() or any(char.isspace() or ord(char) < 32 for char in self.model):
            raise ConfigurationError("LLM_MODEL must be a nonempty model identifier")
        if self.enable_thinking is not None and type(self.enable_thinking) is not bool:
            raise ConfigurationError("LLM_ENABLE_THINKING must be true or false")
        if type(self.max_output_tokens) is not int or self.max_output_tokens <= 0:
            raise ConfigurationError("LLM_MAX_OUTPUT_TOKENS must be a positive integer")
        if self.thinking_budget is not None:
            if self.provider == "deepseek":
                raise ConfigurationError("LLM_THINKING_BUDGET is not supported by deepseek provider")
            if (
                self.enable_thinking is False or type(self.thinking_budget) is not int
                or not 0 < self.thinking_budget < self.max_output_tokens
            ):
                raise ConfigurationError("LLM_THINKING_BUDGET must leave room for an answer in thinking mode")

    @classmethod
    def from_env(cls, environ: Mapping[str, str] | None = None) -> "LLMSettings":
        source = os.environ if environ is None else environ
        raw_provider = source.get("LLM_PROVIDER")
        if raw_provider not in ("qwen", "deepseek"):
            raise ConfigurationError("Explicit model calls require LLM_PROVIDER=qwen or LLM_PROVIDER=deepseek")
        provider: SupportedProvider = raw_provider
        default_base_url, default_model = PROVIDER_DEFAULTS[provider]
        thinking = source.get("LLM_ENABLE_THINKING")
        if thinking is not None and thinking not in {"true", "false"}:
            raise ConfigurationError("LLM_ENABLE_THINKING must be true or false")
        limit = source.get("LLM_MAX_OUTPUT_TOKENS", "512")
        if re.fullmatch(r"[1-9][0-9]{0,8}", limit) is None:
            raise ConfigurationError("LLM_MAX_OUTPUT_TOKENS must be a positive integer")
        thinking_budget = source.get("LLM_THINKING_BUDGET")
        if thinking_budget is not None and re.fullmatch(r"[1-9][0-9]{0,8}", thinking_budget) is None:
            raise ConfigurationError("LLM_THINKING_BUDGET must be a positive integer")
        return cls(
            api_key=source.get("LLM_API_KEY", ""),
            base_url=source.get("LLM_BASE_URL", default_base_url),
            model=source.get("LLM_MODEL", default_model),
            enable_thinking=None if thinking is None else thinking == "true",
            max_output_tokens=int(limit),
            thinking_budget=int(thinking_budget) if thinking_budget is not None else None,
            provider=provider,
        )
