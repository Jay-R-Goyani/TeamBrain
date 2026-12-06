"""The consumer loop: DocumentChanged events in, findings reported to core, offsets committed.

Delivery is at-least-once. An offset is committed only when it and every earlier offset of its
partition are finished (reported, or deliberately skipped), so a crash re-delivers anything
unfinished, and core's report endpoint makes a repeat harmless.

Indexing runs after the event is published, so core often answers "not indexed yet" (409) at first.
Such a document waits in memory for a retry with exponential backoff while the partition keeps
flowing: later events are processed, but the committed offset stays below the waiting one. A newer
event for the same document replaces the waiting one; a deletion cancels it. Too many waiting
documents pause fetching (backpressure) until some finish; a document still not indexed after
``not_indexed_max_wait_seconds`` is given up on (logged), since indexing evidently failed or is
off. Core being unreachable is retried without a limit: nothing is lost, the worker just waits.
"""

from __future__ import annotations

import json
import logging
import threading
import time
import uuid
from collections.abc import Callable, Iterable
from dataclasses import dataclass
from typing import Protocol

from . import SCANNER
from .config import RetrySettings
from .core_api import CoreApi, RejectedError, ReportOutcome, TextStatus, TransientError
from .scanner import Scanner

log = logging.getLogger("sensitive_data.consumer")

TopicPartition = tuple[str, int]


class Message(Protocol):
    def topic(self) -> str: ...
    def partition(self) -> int: ...
    def offset(self) -> int: ...
    def value(self) -> bytes | None: ...


class Consumer(Protocol):
    """What the loop needs from Kafka (see :mod:`sensitive_data.kafka` for the real one)."""

    def poll(self, timeout: float) -> Message | None: ...
    def commit(self, offsets: dict[TopicPartition, int]) -> None: ...
    def pause(self, partitions: list[TopicPartition]) -> None: ...
    def resume(self, partitions: list[TopicPartition]) -> None: ...
    def assignment(self) -> list[TopicPartition]: ...


@dataclass(frozen=True)
class ChangeEvent:
    """``DocumentChanged`` as core externalizes it (ids only, never content)."""

    tenant_id: str
    document_id: str
    source: str
    version: int
    change: str

    @classmethod
    def parse(cls, raw: bytes | None) -> ChangeEvent:
        try:
            body = json.loads(raw or b"")
            event = cls(
                tenant_id=str(uuid.UUID(body["tenantId"])),
                document_id=str(uuid.UUID(body["documentId"])),
                source=str(body.get("source") or ""),
                version=int(body["sourceVersion"]),
                change=str(body["change"]),
            )
        except (ValueError, KeyError, TypeError, AttributeError):
            raise ValueError("not a DocumentChanged event") from None
        if event.change not in ("CREATED", "UPDATED", "PERMISSIONS", "DELETED") or event.version < 0:
            raise ValueError("not a DocumentChanged event")
        return event

    def fields(self) -> dict:
        return {
            "tenant": self.tenant_id,
            "document": self.document_id,
            "version": self.version,
            "change": self.change,
            "source": self.source,
        }


class OffsetTracker:
    """Per partition: offsets received but unfinished; the commit position is the lowest of them."""

    def __init__(self) -> None:
        self._open: dict[TopicPartition, set[int]] = {}
        self._next: dict[TopicPartition, int] = {}
        self._committed: dict[TopicPartition, int] = {}

    def received(self, tp: TopicPartition, offset: int) -> None:
        # the first offset seen is where the group's position already is: nothing to commit yet
        self._committed.setdefault(tp, offset)
        self._open.setdefault(tp, set()).add(offset)
        self._next[tp] = max(self._next.get(tp, 0), offset + 1)

    def done(self, tp: TopicPartition, offset: int) -> None:
        self._open.get(tp, set()).discard(offset)

    def committable(self, partitions: Iterable[TopicPartition] | None = None) -> dict[TopicPartition, int]:
        """Positions (next offset to read) that moved past what was last committed."""
        out = {}
        for tp in self._next if partitions is None else partitions:
            if tp not in self._next:
                continue
            open_offsets = self._open.get(tp)
            position = min(open_offsets) if open_offsets else self._next[tp]
            if position > self._committed.get(tp, -1):
                out[tp] = position
        return out

    def committed(self, offsets: dict[TopicPartition, int]) -> None:
        self._committed.update(offsets)

    def forget(self, tp: TopicPartition) -> None:
        self._open.pop(tp, None)
        self._next.pop(tp, None)
        self._committed.pop(tp, None)


@dataclass
class _Job:
    event: ChangeEvent
    tp: TopicPartition
    offset: int
    attempts: int = 0
    due: float = 0.0
    # when core first said "not indexed yet" (the give-up clock; waiting for core itself doesn't count)
    not_indexed_since: float | None = None


class Processor:
    def __init__(
        self,
        consumer: Consumer,
        api: CoreApi,
        scanner: Scanner,
        retry: RetrySettings,
        clock: Callable[[], float] = time.monotonic,
        max_poll_wait: float = 1.0,
    ):
        self.consumer = consumer
        self.api = api
        self.scanner = scanner
        self.retry = retry
        self.clock = clock
        self.max_poll_wait = max_poll_wait
        self.offsets = OffsetTracker()
        self.waiting: dict[tuple[str, str], _Job] = {}
        self.paused = False

    # --- the loop ----------------------------------------------------------------------------

    def run(self, stop: threading.Event) -> None:
        while not stop.is_set():
            self.step()

    def step(self) -> None:
        message = self.consumer.poll(self._poll_timeout())
        if message is not None:
            self.handle(message)
        self.run_due()
        self._backpressure()
        self.commit()

    def shutdown(self) -> None:
        """Commits what's finished; anything still waiting is re-delivered to the next consumer."""
        self.commit()
        if self.waiting:
            log.info(
                "stopping with documents still waiting", extra={"fields": {"waiting": len(self.waiting)}}
            )

    def _poll_timeout(self) -> float:
        if not self.waiting:
            return self.max_poll_wait
        soonest = min(job.due for job in self.waiting.values())
        return min(self.max_poll_wait, max(0.0, soonest - self.clock()))

    # --- events ------------------------------------------------------------------------------

    def handle(self, message: Message) -> None:
        tp, offset = (message.topic(), message.partition()), message.offset()
        self.offsets.received(tp, offset)
        try:
            event = ChangeEvent.parse(message.value())
        except ValueError:
            log.warning(
                "skipped a message that isn't a DocumentChanged event",
                extra={"fields": {"partition": tp[1], "offset": offset}},
            )
            self.offsets.done(tp, offset)
            return
        key = (event.tenant_id, event.document_id)
        if event.change == "DELETED":
            # core removes the findings itself; a scan still waiting is pointless now
            self._drop(key, "deleted")
            self.offsets.done(tp, offset)
            return
        if event.change == "PERMISSIONS":
            # same text, nothing to scan (who may read it is core's business, never the scanner's)
            self.offsets.done(tp, offset)
            return
        # CREATED / UPDATED: a newer event for a document that's waiting replaces it
        self._drop(key, "superseded")
        self._attempt(_Job(event, tp, offset))

    def run_due(self) -> None:
        now = self.clock()
        for key, job in sorted(self.waiting.items(), key=lambda kv: kv[1].due):
            if job.due > now:
                break
            del self.waiting[key]
            self._attempt(job)

    def _drop(self, key: tuple[str, str], reason: str) -> None:
        job = self.waiting.pop(key, None)
        if job is not None:
            log.debug("dropped a waiting scan", extra={"fields": {**job.event.fields(), "reason": reason}})
            self.offsets.done(job.tp, job.offset)

    def _attempt(self, job: _Job) -> None:
        job.attempts += 1
        event = job.event
        try:
            result = self.api.text(event.tenant_id, event.document_id, event.version)
            if result.status is TextStatus.NOT_INDEXED_YET:
                if job.not_indexed_since is None:
                    job.not_indexed_since = self.clock()
                waited = self.clock() - job.not_indexed_since
                if waited >= self.retry.not_indexed_max_wait_seconds:
                    log.warning(
                        "gave up waiting for indexing",
                        extra={
                            "fields": {
                                **event.fields(),
                                "attempts": job.attempts,
                                "waitedSeconds": round(waited),
                            }
                        },
                    )
                    self._finish(job)
                    return
                self._wait(job, result.retry_after)
                return
            if result.status is not TextStatus.READY:
                # GONE: deleted (its DELETED event follows); NO_TEXT: indexing gave up on it
                log.info(
                    "nothing to scan", extra={"fields": {**event.fields(), "reason": result.status.value}}
                )
                self._finish(job)
                return
            text = result.text
            findings = self.scanner.scan(text.title, text.passages)
            outcome = self.api.report(event.tenant_id, event.document_id, text.version, SCANNER, findings)
            level = logging.ERROR if outcome is ReportOutcome.REJECTED else logging.INFO
            log.log(
                level,
                "scanned",
                extra={
                    "fields": {
                        **event.fields(),
                        "scannedVersion": text.version,
                        "passages": len(text.passages),
                        "outcome": outcome.value,
                        "findings": {f.type: f.count for f in findings},
                    }
                },
            )
            self._finish(job)
        except TransientError as e:
            log.warning(
                "core not reachable, will retry",
                extra={"fields": {**event.fields(), "attempts": job.attempts, "reason": str(e)}},
            )
            self._wait(job, e.retry_after)
        except RejectedError as e:
            log.error(
                "core refused the request, skipped", extra={"fields": {**event.fields(), "reason": str(e)}}
            )
            self._finish(job)

    def _wait(self, job: _Job, retry_after: float | None) -> None:
        backoff = self.retry.initial_seconds * 2 ** min(job.attempts - 1, 20)
        delay = min(self.retry.max_seconds, max(backoff, retry_after or 0.0))
        job.due = self.clock() + delay
        self.waiting[(job.event.tenant_id, job.event.document_id)] = job

    def _finish(self, job: _Job) -> None:
        self.offsets.done(job.tp, job.offset)

    # --- flow control and offsets ------------------------------------------------------------

    def _backpressure(self) -> None:
        if not self.paused and len(self.waiting) >= self.retry.max_pending:
            self.consumer.pause(self.consumer.assignment())
            self.paused = True
            log.warning(
                "paused fetching: too many documents waiting",
                extra={"fields": {"waiting": len(self.waiting)}},
            )
        elif self.paused and len(self.waiting) < self.retry.max_pending:
            self.consumer.resume(self.consumer.assignment())
            self.paused = False
            log.info("resumed fetching", extra={"fields": {"waiting": len(self.waiting)}})

    def commit(self, partitions: Iterable[TopicPartition] | None = None) -> None:
        offsets = self.offsets.committable(partitions)
        if not offsets:
            return
        try:
            self.consumer.commit(offsets)
        except Exception as e:  # a failed commit is retried with the next one
            log.warning("offset commit failed, will retry", extra={"fields": {"reason": type(e).__name__}})
            return
        self.offsets.committed(offsets)

    def on_assign(self, partitions: list[TopicPartition]) -> None:
        for tp in partitions:
            self.offsets.forget(tp)
        if self.paused and partitions:
            self.consumer.pause(partitions)

    def on_revoke(self, partitions: list[TopicPartition]) -> None:
        """Commit what's finished; waiting documents of these partitions go to their next owner."""
        self.commit(partitions)
        self.on_lost(partitions)

    def on_lost(self, partitions: list[TopicPartition]) -> None:
        """Forget these partitions and their waiting documents, without committing anything."""
        revoked = set(partitions)
        for key in [k for k, job in self.waiting.items() if job.tp in revoked]:
            del self.waiting[key]
        for tp in partitions:
            self.offsets.forget(tp)
