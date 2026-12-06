"""A fake Kafka consumer, a fake clock and a mocked core (respx) for the consumer loop tests."""

from __future__ import annotations

import json
import uuid
from collections import deque

import httpx
import pytest
import respx

from sensitive_data.config import RetrySettings
from sensitive_data.consumer import Processor
from sensitive_data.core_api import CoreApi, TokenSource
from sensitive_data.detectors import builtin_detectors
from sensitive_data.scanner import Scanner

TOPIC = "connector.changes"
API = "http://core.test"
TOKEN_URL = "http://keycloak.test/realms/teambrain/protocol/openid-connect/token"
TENANT = "6f1d2c3b-4a59-4e1f-9b2a-7c8d9e0f1a2b"


class FakeMessage:
    def __init__(self, topic: str, partition: int, offset: int, value: bytes):
        self._t, self._p, self._o, self._v = topic, partition, offset, value

    def topic(self):
        return self._t

    def partition(self):
        return self._p

    def offset(self):
        return self._o

    def value(self):
        return self._v


class FakeConsumer:
    """Messages in arrival order; poll skips paused partitions; commits are recorded."""

    def __init__(self, partitions: int = 3):
        self.queue: deque[FakeMessage] = deque()
        self.next_offset = {p: 0 for p in range(partitions)}
        self.partitions = [(TOPIC, p) for p in range(partitions)]
        self.paused: set[tuple[str, int]] = set()
        self.commits: list[dict] = []

    def send(self, value: dict | bytes, partition: int = 0) -> int:
        offset = self.next_offset[partition]
        self.next_offset[partition] += 1
        raw = value if isinstance(value, bytes) else json.dumps(value).encode()
        self.queue.append(FakeMessage(TOPIC, partition, offset, raw))
        return offset

    def poll(self, timeout):
        for message in list(self.queue):
            if (message.topic(), message.partition()) not in self.paused:
                self.queue.remove(message)
                return message
        return None

    def commit(self, offsets):
        self.commits.append(dict(offsets))

    def pause(self, partitions):
        self.paused.update(partitions)

    def resume(self, partitions):
        self.paused.difference_update(partitions)

    def assignment(self):
        return list(self.partitions)

    def committed(self, partition: int = 0) -> int | None:
        """The last committed position of a partition."""
        for c in reversed(self.commits):
            if (TOPIC, partition) in c:
                return c[(TOPIC, partition)]
        return None


class FakeClock:
    def __init__(self):
        self.now = 1000.0

    def __call__(self):
        return self.now

    def advance(self, seconds: float):
        self.now += seconds


def event(document: str, version: int = 1, change: str = "CREATED", tenant: str = TENANT) -> dict:
    return {
        "tenantId": tenant,
        "documentId": document,
        "connectorId": None,
        "source": "confluence",
        "externalId": "page-" + document[:8],
        "sourceVersion": version,
        "change": change,
        "occurredAt": "2026-12-01T10:00:00Z",
    }


def doc_id() -> str:
    return str(uuid.uuid4())


def text_response(version: int, passages: list[str], title: str = "Runbook") -> httpx.Response:
    return httpx.Response(
        200,
        json={
            "documentId": "ignored",
            "tenantId": TENANT,
            "sourceVersion": version,
            "title": title,
            "passages": [{"ordinal": i, "heading": None, "content": p} for i, p in enumerate(passages)],
        },
    )


def not_indexed() -> httpx.Response:
    return httpx.Response(
        409, headers={"Retry-After": "10"}, json={"detail": "not indexed at this version yet"}
    )


def stored() -> httpx.Response:
    return httpx.Response(200, json={"outcome": "stored"})


@pytest.fixture
def clock():
    return FakeClock()


@pytest.fixture
def kafka():
    return FakeConsumer()


@pytest.fixture
def core():
    with respx.mock(assert_all_called=False) as mock:
        mock.post(TOKEN_URL).mock(
            return_value=httpx.Response(200, json={"access_token": "t-1", "expires_in": 300})
        )
        yield mock


@pytest.fixture
def retry():
    return RetrySettings(initial_seconds=5, max_seconds=60, not_indexed_max_wait_seconds=600, max_pending=50)


@pytest.fixture
def processor(kafka, core, clock, retry):
    http = httpx.Client()
    tokens = TokenSource(http, TOKEN_URL, "teambrain-worker", "test-secret", clock=clock)
    yield Processor(kafka, CoreApi(http, API, tokens), Scanner(builtin_detectors()), retry, clock=clock)
    http.close()


def text_route(core, document: str):
    return core.get(f"{API}/api/v1/internal/documents/{document}/text")


def report_route(core, document: str):
    return core.put(f"{API}/api/v1/internal/documents/{document}/sensitive-findings")
