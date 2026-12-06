"""Settings from environment variables, with the repo's .env as a fallback for local runs.

``TEAMBRAIN_ENV_FILE`` points at a KEY=value file (``make worker-run`` passes the repo-root .env, the
same file core and docker compose read). Real environment variables always win over the file.
"""

from __future__ import annotations

import os
from collections.abc import Mapping
from dataclasses import dataclass
from pathlib import Path


class ConfigError(ValueError):
    pass


def read_env_file(path: str | os.PathLike | None) -> dict[str, str]:
    if not path or not Path(path).is_file():
        return {}
    values = {}
    for line in Path(path).read_text().splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, _, value = line.partition("=")
        value = value.strip()
        if len(value) >= 2 and value[0] == value[-1] and value[0] in "\"'":
            value = value[1:-1]
        values[key.strip()] = value
    return values


@dataclass(frozen=True)
class RetrySettings:
    # backoff for a document that isn't indexed yet, or while core/Keycloak is unreachable
    initial_seconds: float = 5.0
    max_seconds: float = 300.0
    # how long to wait for indexing before giving up on a document (a later change scans it again)
    not_indexed_max_wait_seconds: float = 3600.0
    # documents waiting for a retry before the consumer pauses fetching (backpressure)
    max_pending: int = 500


@dataclass(frozen=True)
class Settings:
    bootstrap_servers: str
    topic: str
    group_id: str
    auto_offset_reset: str
    api_url: str
    token_url: str
    token_host_header: str | None
    client_id: str
    client_secret: str
    http_timeout_seconds: float
    retry: RetrySettings
    detectors: tuple[str, ...]
    detector_plugins: tuple[str, ...]
    entropy_threshold: float
    log_level: str

    def __repr__(self) -> str:  # never print the client secret
        return f"Settings(topic={self.topic!r}, group_id={self.group_id!r}, api_url={self.api_url!r})"

    @classmethod
    def from_env(cls, environ: Mapping[str, str] | None = None) -> Settings:
        environ = os.environ if environ is None else environ
        file = read_env_file(environ.get("TEAMBRAIN_ENV_FILE"))

        def get(key: str, default: str | None = None) -> str | None:
            value = environ.get(key)
            if value is None or value == "":
                value = file.get(key) or default
            return value

        def number(key: str, default: float) -> float:
            raw = get(key)
            try:
                value = float(raw) if raw is not None else default
            except ValueError:
                raise ConfigError(f"{key} must be a number") from None
            if value < 0:
                raise ConfigError(f"{key} must not be negative")
            return value

        def names(key: str) -> tuple[str, ...]:
            return tuple(n.strip() for n in (get(key) or "").split(",") if n.strip())

        secret = get("TEAMBRAIN_WORKER_CLIENT_SECRET")
        if not secret:
            raise ConfigError("TEAMBRAIN_WORKER_CLIENT_SECRET is not set (Keycloak client teambrain-worker)")
        keycloak_port = get("KEYCLOAK_HOST_PORT", "18080")
        offset_reset = get("KAFKA_AUTO_OFFSET_RESET", "earliest")
        if offset_reset not in ("earliest", "latest"):
            raise ConfigError("KAFKA_AUTO_OFFSET_RESET must be earliest or latest")
        max_pending = int(number("SENSITIVE_MAX_PENDING", 500))
        if max_pending < 1:
            raise ConfigError("SENSITIVE_MAX_PENDING must be at least 1")
        return cls(
            bootstrap_servers=get("KAFKA_BOOTSTRAP_SERVERS", f"localhost:{get('KAFKA_HOST_PORT', '19092')}"),
            topic=get("KAFKA_TOPIC", "connector.changes"),
            group_id=get("KAFKA_GROUP_ID", "sensitive-data"),
            auto_offset_reset=offset_reset,
            api_url=get("TEAMBRAIN_API_URL", "http://127.0.0.1:8080").rstrip("/"),
            token_url=get(
                "TEAMBRAIN_TOKEN_URL",
                f"http://localhost:{keycloak_port}/realms/teambrain/protocol/openid-connect/token",
            ),
            token_host_header=get("TEAMBRAIN_TOKEN_HOST_HEADER"),
            client_id=get("TEAMBRAIN_WORKER_CLIENT_ID", "teambrain-worker"),
            client_secret=secret,
            http_timeout_seconds=number("SENSITIVE_HTTP_TIMEOUT_SECONDS", 30),
            retry=RetrySettings(
                initial_seconds=number("SENSITIVE_RETRY_INITIAL_SECONDS", 5),
                max_seconds=number("SENSITIVE_RETRY_MAX_SECONDS", 300),
                not_indexed_max_wait_seconds=number("SENSITIVE_NOT_INDEXED_MAX_WAIT_SECONDS", 3600),
                max_pending=max_pending,
            ),
            detectors=names("SENSITIVE_DETECTORS"),
            detector_plugins=names("SENSITIVE_DETECTOR_PLUGINS"),
            entropy_threshold=number("SENSITIVE_ENTROPY_THRESHOLD", 3.0),
            log_level=(get("LOG_LEVEL", "INFO") or "INFO").upper(),
        )
