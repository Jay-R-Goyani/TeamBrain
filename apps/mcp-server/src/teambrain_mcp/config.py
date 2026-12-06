"""Settings, from the environment only. TEAMBRAIN_TOKEN is the one secret here and is never logged."""

from __future__ import annotations

import os
import sys
from collections.abc import Mapping
from dataclasses import dataclass
from pathlib import Path
from urllib.parse import urlsplit

DEFAULT_API_URL = "http://localhost:8080"
DEFAULT_ISSUER = "http://localhost:18080/realms/teambrain"
DEFAULT_CLIENT_ID = "teambrain-mcp"
# a normal Keycloak session (same idle/max lifetime as the web app); "openid offline_access" asks
# for an offline token instead, where the realm grants users the offline_access role
DEFAULT_SCOPE = "openid"
LOCAL_HOSTS = {"localhost", "127.0.0.1", "::1"}


class ConfigError(ValueError):
    pass


@dataclass(frozen=True)
class Settings:
    api_url: str
    issuer: str
    client_id: str
    scope: str
    credentials_file: Path
    static_token: str | None
    timeout: float
    answer_timeout: float

    @classmethod
    def from_env(cls, env: Mapping[str, str] | None = None) -> Settings:
        env = os.environ if env is None else env
        api_url = env.get("TEAMBRAIN_API_URL", DEFAULT_API_URL).rstrip("/")
        issuer = env.get("TEAMBRAIN_ISSUER", DEFAULT_ISSUER).rstrip("/")
        require_safe_url(api_url, "TEAMBRAIN_API_URL")
        require_safe_url(issuer, "TEAMBRAIN_ISSUER")
        credentials = env.get("TEAMBRAIN_MCP_CREDENTIALS")
        return cls(
            api_url=api_url,
            issuer=issuer,
            client_id=env.get("TEAMBRAIN_MCP_CLIENT_ID", DEFAULT_CLIENT_ID),
            scope=env.get("TEAMBRAIN_MCP_SCOPE", DEFAULT_SCOPE),
            credentials_file=Path(credentials).expanduser() if credentials else default_credentials_file(env),
            static_token=env.get("TEAMBRAIN_TOKEN") or None,
            timeout=_seconds(env, "TEAMBRAIN_MCP_TIMEOUT", 30.0),
            # a grounded answer waits for retrieval and the model
            answer_timeout=_seconds(env, "TEAMBRAIN_MCP_ANSWER_TIMEOUT", 120.0),
        )


def default_credentials_file(env: Mapping[str, str], platform: str = sys.platform, home: Path | None = None) -> Path:
    """The platform's per-user config directory, never the working directory."""
    home = home or Path.home()
    if platform == "darwin":
        base = home / "Library" / "Application Support"
    elif platform.startswith("win"):
        base = Path(env.get("APPDATA") or home / "AppData" / "Roaming")
    else:
        base = Path(env.get("XDG_CONFIG_HOME") or home / ".config")
    return base / "teambrain-mcp" / "credentials.json"


def require_safe_url(url: str, name: str) -> None:
    """Tokens only travel over HTTPS, or plain HTTP to this machine (local development)."""
    parts = urlsplit(url)
    host = (parts.hostname or "").lower()
    if parts.scheme == "https" and host:
        return
    if parts.scheme == "http" and (host in LOCAL_HOSTS or host.endswith(".localhost")):
        return
    raise ConfigError(f"{name} must be an https:// URL (plain http only for localhost): {url!r}")


def _seconds(env: Mapping[str, str], name: str, default: float) -> float:
    raw = env.get(name)
    if not raw:
        return default
    try:
        value = float(raw)
    except ValueError:
        raise ConfigError(f"{name} must be a number of seconds, got {raw!r}") from None
    if value <= 0:
        raise ConfigError(f"{name} must be positive")
    return value
