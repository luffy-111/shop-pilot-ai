import hmac

from app.core.settings import Settings


class ServiceAuthenticationError(ValueError):
    pass


class InternalServiceAuth:
    def __init__(self, settings: Settings) -> None:
        self._settings = settings

    def verify_java_to_python(self, supplied: str | None) -> None:
        if not isinstance(supplied, str) or not hmac.compare_digest(
            supplied.encode("utf-8"), self._settings.java_to_python_service_key.encode("utf-8")
        ):
            raise ServiceAuthenticationError("Internal service authentication failed")

    def python_to_java_credential(self) -> str:
        return self._settings.python_to_java_service_key

    def __repr__(self) -> str:
        return "InternalServiceAuth[credentials redacted]"

