import os
from dataclasses import dataclass, field
from enum import StrEnum
from typing import Mapping
from urllib.parse import urlsplit


class ConfigurationError(ValueError):
    pass


class WorkerMode(StrEnum):
    MOCK = "mock"
    REAL = "real"

    @classmethod
    def from_env(cls) -> "WorkerMode":
        try:
            return cls(os.getenv("J01_WORKER_MODE", cls.MOCK))
        except ValueError:
            raise ConfigurationError("J01_WORKER_MODE must be mock or real") from None


SEMANTIC_SSE_PROFILE = "b3-4-semantic-v1"
UNIFIED_SSE_PROFILE = "p11-unified-v1"


class SemanticMode(StrEnum):
    RULES = "rules"
    LLM = "llm"
    UNIFIED = "unified"

    @classmethod
    def from_env(cls, worker: WorkerMode) -> "SemanticMode":
        try:
            mode = cls(os.getenv("J01_SEMANTIC_MODE", cls.RULES))
        except ValueError:
            raise ConfigurationError("J01_SEMANTIC_MODE must be rules, llm or unified") from None
        if mode is not cls.RULES and worker is not WorkerMode.REAL:
            raise ConfigurationError("LLM semantic mode requires the real Worker")
        return mode


class SemanticPlanMode(StrEnum):
    """M2 受控语义计划开关：默认 legacy，仅显式配置 SEMANTIC_PLAN_MODE=typed 时启用类型化路径。"""

    LEGACY = "legacy"
    TYPED = "typed"

    @classmethod
    def from_env(cls, *, context_enabled: bool = False, worker: WorkerMode = WorkerMode.REAL) -> "SemanticPlanMode":
        try:
            mode = cls(os.getenv("SEMANTIC_PLAN_MODE", cls.LEGACY))
        except ValueError:
            raise ConfigurationError("SEMANTIC_PLAN_MODE must be legacy or typed") from None
        if mode is cls.TYPED and (worker is not WorkerMode.REAL or not context_enabled):
            raise ConfigurationError("SEMANTIC_PLAN_MODE=typed requires real worker and J01_CONTEXT_ENABLED=true")
        return mode


@dataclass(frozen=True)
class Settings:
    python_to_java_service_key: str = field(repr=False)
    java_to_python_service_key: str = field(repr=False)
    java_internal_base_url: str

    def __post_init__(self) -> None:
        keys = (self.python_to_java_service_key, self.java_to_python_service_key)
        if any(not isinstance(key, str) or not key.strip() for key in keys) or keys[0] == keys[1]:
            raise ConfigurationError("Two independent nonblank internal service keys are required")
        try:
            url = urlsplit(self.java_internal_base_url)
            valid = (
                url.scheme in {"http", "https"}
                and bool(url.hostname)
                and url.username is None
                and url.password is None
                and not url.query
                and not url.fragment
                and url.path in {"", "/"}
                and url.port != 0
            )
        except (TypeError, ValueError):
            valid = False
        if not valid:
            raise ConfigurationError("A valid Java internal service origin is required")

    @classmethod
    def from_env(cls, environ: Mapping[str, str] | None = None) -> "Settings":
        source = os.environ if environ is None else environ
        return cls(
            python_to_java_service_key=source.get("PYTHON_TO_JAVA_SERVICE_KEY", ""),
            java_to_python_service_key=source.get("JAVA_TO_PYTHON_SERVICE_KEY", ""),
            java_internal_base_url=source.get("JAVA_INTERNAL_BASE_URL", ""),
        )

