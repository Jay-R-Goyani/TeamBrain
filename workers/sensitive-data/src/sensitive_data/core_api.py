"""Core's internal worker API, called with the worker's own Keycloak service account.

- ``GET /api/v1/internal/documents/{id}/text?tenantId=&version=``: the document's indexed passages,
  once indexed at that version or later (200); 409 + Retry-After while indexing hasn't caught up;
  422 if indexing gave up; 404 if the document is gone (or isn't in that tenant).
- ``PUT /api/v1/internal/documents/{id}/sensitive-findings``: replaces the document's findings;
  ``stale`` when a newer scan is already stored.

Errors are sorted for the consumer: :class:`TransientError` (try again later: network, 5xx, 429,
Keycloak down), :class:`RejectedError` (skip this document) and :class:`FatalError` (stop:
credentials or roles are wrong, retrying won't help).
Response bodies are never logged.
"""

from __future__ import annotations

import enum
import time
from collections.abc import Callable, Sequence
from dataclasses import dataclass

import httpx

from .scanner import Finding, Passage


class TransientError(Exception):
    def __init__(self, message: str, retry_after: float | None = None):
        super().__init__(message)
        self.retry_after = retry_after


class FatalError(Exception):
    pass


class RejectedError(Exception):
    """Core refused this one request (a 4xx it shouldn't give): skip the document, don't retry."""


def _retry_after(response: httpx.Response) -> float | None:
    try:
        return max(0.0, float(response.headers.get("Retry-After", "")))
    except ValueError:
        return None


class TokenSource:
    """Client-credentials tokens for the worker client, cached until shortly before they expire."""

    def __init__(
        self,
        http: httpx.Client,
        token_url: str,
        client_id: str,
        client_secret: str,
        host_header: str | None = None,
        clock: Callable[[], float] = time.monotonic,
    ):
        self._http = http
        self._url = token_url
        self._form = {
            "grant_type": "client_credentials",
            "client_id": client_id,
            "client_secret": client_secret,
        }
        # Keycloak in dev mode names the issuer after the Host it was asked on; from a container,
        # asking as localhost:<port> gets tokens core accepts
        self._headers = {"Host": host_header} if host_header else {}
        self._clock = clock
        self._token: str | None = None
        self._expires = 0.0

    def __repr__(self) -> str:
        return f"TokenSource(url={self._url!r}, client_id={self._form['client_id']!r})"

    def get(self) -> str:
        if self._token is None or self._clock() >= self._expires:
            try:
                response = self._http.post(self._url, data=self._form, headers=self._headers)
            except httpx.TransportError as e:
                raise TransientError(f"Keycloak unreachable ({type(e).__name__})") from None
            if response.status_code in (400, 401):
                # invalid_client / unauthorized_client: wrong secret or client not set up
                raise FatalError(f"Keycloak refused the worker client (HTTP {response.status_code})")
            if response.status_code != 200:
                raise TransientError(f"Keycloak token request failed (HTTP {response.status_code})")
            body = response.json()
            self._token = body["access_token"]
            # renew 30 s early (Keycloak's default lifetime is 5 minutes)
            self._expires = self._clock() + max(0.0, float(body.get("expires_in", 60)) - 30)
        return self._token

    def invalidate(self) -> None:
        self._token = None


class TextStatus(enum.Enum):
    READY = "ready"
    NOT_INDEXED_YET = "not_indexed_yet"
    NO_TEXT = "no_text"
    GONE = "gone"


@dataclass(frozen=True)
class DocumentText:
    version: int
    title: str | None
    passages: tuple[Passage, ...]

    def __repr__(self) -> str:  # never print the text
        return f"DocumentText(version={self.version}, passages={len(self.passages)})"


@dataclass(frozen=True)
class TextResult:
    status: TextStatus
    text: DocumentText | None = None
    retry_after: float | None = None


class ReportOutcome(enum.Enum):
    STORED = "stored"
    STALE = "stale"
    GONE = "gone"
    REJECTED = "rejected"


class CoreApi:
    def __init__(self, http: httpx.Client, base_url: str, tokens: TokenSource):
        self._http = http
        self._base = base_url.rstrip("/") + "/api/v1/internal/documents"
        self._tokens = tokens

    def text(self, tenant_id: str, document_id: str, version: int) -> TextResult:
        response = self._send(
            "GET", f"{self._base}/{document_id}/text", params={"tenantId": tenant_id, "version": version}
        )
        match response.status_code:
            case 200:
                body = response.json()
                passages = tuple(
                    Passage(int(p["ordinal"]), p.get("heading"), p.get("content") or "")
                    for p in body.get("passages", [])
                )
                return TextResult(
                    TextStatus.READY, DocumentText(int(body["sourceVersion"]), body.get("title"), passages)
                )
            case 409:
                return TextResult(TextStatus.NOT_INDEXED_YET, retry_after=_retry_after(response))
            case 422:
                return TextResult(TextStatus.NO_TEXT)
            case 404:
                return TextResult(TextStatus.GONE)
        raise self._unexpected(response)

    def report(
        self, tenant_id: str, document_id: str, version: int, scanner: str, findings: Sequence[Finding]
    ) -> ReportOutcome:
        payload = {
            "tenantId": tenant_id,
            "sourceVersion": version,
            "scanner": scanner,
            "findings": [f.to_json() for f in findings],
        }
        response = self._send("PUT", f"{self._base}/{document_id}/sensitive-findings", json=payload)
        match response.status_code:
            case 200:
                return (
                    ReportOutcome.STALE if response.json().get("outcome") == "stale" else ReportOutcome.STORED
                )
            case 404:
                return ReportOutcome.GONE
            case 400 | 422:
                return ReportOutcome.REJECTED
        raise self._unexpected(response)

    def _send(self, method: str, url: str, **kwargs) -> httpx.Response:
        for attempt in (1, 2):
            headers = {"Authorization": f"Bearer {self._tokens.get()}"}
            try:
                response = self._http.request(method, url, headers=headers, **kwargs)
            except httpx.TransportError as e:
                raise TransientError(f"core unreachable ({type(e).__name__})") from None
            if response.status_code == 401 and attempt == 1:
                # expired or revoked early: get a new token once
                self._tokens.invalidate()
                continue
            return response
        raise FatalError("core rejects the worker's token (HTTP 401)")

    @staticmethod
    def _unexpected(response: httpx.Response) -> Exception:
        status = response.status_code
        if status == 403:
            return FatalError(
                "core refused the worker (HTTP 403): check the teambrain-worker role and client"
            )
        if status == 429 or status >= 500:
            return TransientError(f"core answered HTTP {status}", _retry_after(response))
        return RejectedError(f"unexpected answer from core (HTTP {status})")
