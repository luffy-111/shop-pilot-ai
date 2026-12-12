"""仅由知识检索基础设施的调用方显式加载。"""

import os
import re
from dataclasses import dataclass, field
from typing import Mapping
from urllib.parse import urlsplit

from app.core.settings import ConfigurationError


@dataclass(frozen=True)
class QdrantSettings:
    url: str
    collection: str
    index_config_id: str
    dense_size: int
    api_key: str | None = field(default=None, repr=False)
    timeout_seconds: int = 5
    max_batch_size: int = 64
    max_top_k: int = 20
    source_proof_key: str | None = field(default=None, repr=False)
    sparse_profile_id: str | None = None
    archived_documents: frozenset[str] = frozenset()

    def __post_init__(self) -> None:
        if len(self.archived_documents) > 100 or any(
            not re.fullmatch(r"[1-9][0-9]{0,18}:[1-9][0-9]{0,18}", entry)
            or any(int(value) > 2**63 - 1 for value in entry.split(":"))
            for entry in self.archived_documents
        ):
            raise ConfigurationError("KNOWLEDGE_ARCHIVED_DOCUMENTS requires up to 100 merchant_id:document_id pairs")
        try:
            origin = urlsplit(self.url)
            valid_origin = (
                origin.scheme in {"http", "https"}
                and bool(origin.hostname) and origin.port != 0
                and origin.username is None and origin.password is None
                and origin.path in {"", "/"}
                and not any(char.isspace() or ord(char) < 32 or char in "?#\\" for char in self.url)
                and (origin.scheme == "https" or origin.hostname in {"127.0.0.1", "::1", "localhost"})
            )
        except ValueError:
            valid_origin = False
        if not valid_origin:
            raise ConfigurationError("QDRANT_URL must be an HTTPS origin or an HTTP loopback origin")
        if self.api_key is not None and (
            not self.api_key or any(not 33 <= ord(char) <= 126 for char in self.api_key)
        ):
            raise ConfigurationError("QDRANT_API_KEY must be a credential without whitespace")
        if self.source_proof_key is not None and not re.fullmatch(r"[A-Za-z0-9_-]{43}", self.source_proof_key):
            raise ConfigurationError("KNOWLEDGE_SOURCE_PROOF_KEY must be a 32-byte base64url credential")
        if not re.fullmatch(r"[a-z0-9][a-z0-9_-]{0,62}", self.collection):
            raise ConfigurationError("QDRANT_COLLECTION must be a lowercase collection identifier")
        if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,63}", self.index_config_id):
            raise ConfigurationError("QDRANT_INDEX_CONFIG_ID must be a valid configuration identifier")
        if self.sparse_profile_id is not None and (
            not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,63}", self.sparse_profile_id) or self.source_proof_key is None
        ):
            raise ConfigurationError("A hybrid collection requires a versioned sparse profile and source proof key")
        for key, value, maximum in (
            ("QDRANT_DENSE_SIZE", self.dense_size, 65536),
            ("QDRANT_TIMEOUT_SECONDS", self.timeout_seconds, 60),
            ("QDRANT_MAX_BATCH_SIZE", self.max_batch_size, 256),
            ("QDRANT_MAX_TOP_K", self.max_top_k, 50),
        ):
            if type(value) is not int or not 1 <= value <= maximum:
                raise ConfigurationError(f"{key} must be an integer from 1 to {maximum}")

    @classmethod
    def from_env(cls, environ: Mapping[str, str] | None = None) -> "QdrantSettings | None":
        source = os.environ if environ is None else environ
        enabled = source.get("QDRANT_ENABLED", "false")
        if enabled == "false":
            return None
        if enabled != "true":
            raise ConfigurationError("QDRANT_ENABLED must be true or false")

        def integer(key: str, default: str = "") -> int:
            value = source.get(key, default)
            if not re.fullmatch(r"[1-9][0-9]{0,4}", value):
                raise ConfigurationError(f"{key} must be a positive integer")
            return int(value)

        archive = source.get("KNOWLEDGE_ARCHIVED_DOCUMENTS", "")
        entries = archive.split(",") if archive else []
        if len(set(entries)) != len(entries):
            raise ConfigurationError("KNOWLEDGE_ARCHIVED_DOCUMENTS contains duplicate pairs")
        return cls(
            url=source.get("QDRANT_URL", ""),
            api_key=source.get("QDRANT_API_KEY") or None,
            collection=source.get("QDRANT_COLLECTION", ""),
            index_config_id=source.get("QDRANT_INDEX_CONFIG_ID", ""),
            dense_size=integer("QDRANT_DENSE_SIZE"),
            timeout_seconds=integer("QDRANT_TIMEOUT_SECONDS", "5"),
            max_batch_size=integer("QDRANT_MAX_BATCH_SIZE", "64"),
            max_top_k=integer("QDRANT_MAX_TOP_K", "20"),
            source_proof_key=source.get("KNOWLEDGE_SOURCE_PROOF_KEY") or None,
            sparse_profile_id=source.get("QDRANT_SPARSE_PROFILE_ID") or None,
            archived_documents=frozenset(entries),
        )
