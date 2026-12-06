"""The real Kafka consumer (confluent-kafka / librdkafka) behind the loop's small interface."""

from __future__ import annotations

import logging
from collections.abc import Callable

from confluent_kafka import Consumer as _Consumer
from confluent_kafka import KafkaError, KafkaException, Message, TopicPartition

from .config import Settings

log = logging.getLogger("sensitive_data.kafka")

Partitions = list[tuple[str, int]]


class KafkaConsumer:
    def __init__(self, settings: Settings):
        self._consumer = _Consumer(
            {
                "bootstrap.servers": settings.bootstrap_servers,
                "group.id": settings.group_id,
                "client.id": "teambrain-sensitive-data",
                # offsets are committed by the loop, only for finished work
                "enable.auto.commit": False,
                "enable.auto.offset.store": False,
                # a new group scans every document that changed since the topic began
                "auto.offset.reset": settings.auto_offset_reset,
                # a slow scan must not cost the partitions; the loop polls at least every second anyway
                "max.poll.interval.ms": 600_000,
            },
            # librdkafka's own messages (connection errors, ...) as JSON lines like ours
            logger=logging.getLogger("sensitive_data.librdkafka"),
        )

    def subscribe(
        self,
        topic: str,
        on_assign: Callable[[Partitions], None],
        on_revoke: Callable[[Partitions], None],
        on_lost: Callable[[Partitions], None],
    ) -> None:
        def assigned(_consumer, partitions: list[TopicPartition]) -> None:
            log.info(
                "partitions assigned", extra={"fields": {"partitions": [p.partition for p in partitions]}}
            )
            on_assign([(p.topic, p.partition) for p in partitions])

        def revoked(_consumer, partitions: list[TopicPartition]) -> None:
            log.info(
                "partitions revoked", extra={"fields": {"partitions": [p.partition for p in partitions]}}
            )
            on_revoke([(p.topic, p.partition) for p in partitions])

        def lost(_consumer, partitions: list[TopicPartition]) -> None:
            # the group moved on without us (e.g. a missed poll deadline): these offsets aren't ours to commit
            log.warning(
                "partitions lost", extra={"fields": {"partitions": [p.partition for p in partitions]}}
            )
            on_lost([(p.topic, p.partition) for p in partitions])

        self._consumer.subscribe([topic], on_assign=assigned, on_revoke=revoked, on_lost=lost)

    def poll(self, timeout: float) -> Message | None:
        message = self._consumer.poll(timeout)
        if message is None:
            return None
        error = message.error()
        if error is not None:
            if error.fatal():
                raise KafkaException(error)
            if error.code() != KafkaError._PARTITION_EOF:
                log.warning(
                    "Kafka error", extra={"fields": {"code": error.name(), "retriable": error.retriable()}}
                )
            return None
        return message

    def commit(self, offsets: dict[tuple[str, int], int]) -> None:
        self._consumer.commit(
            offsets=[
                TopicPartition(topic, partition, offset) for (topic, partition), offset in offsets.items()
            ],
            asynchronous=False,
        )

    def pause(self, partitions: Partitions) -> None:
        if partitions:
            self._consumer.pause([TopicPartition(t, p) for t, p in partitions])

    def resume(self, partitions: Partitions) -> None:
        if partitions:
            self._consumer.resume([TopicPartition(t, p) for t, p in partitions])

    def assignment(self) -> Partitions:
        return [(p.topic, p.partition) for p in self._consumer.assignment()]

    def close(self) -> None:
        self._consumer.close()
