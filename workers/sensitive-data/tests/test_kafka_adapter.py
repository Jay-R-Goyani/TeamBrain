from confluent_kafka import TopicPartition

from sensitive_data import kafka
from sensitive_data.config import Settings


class RecordingConsumer:
    def __init__(self, config, **kwargs):
        self.config = config
        self.commits = []
        self.subscribed = None

    def subscribe(self, topics, **callbacks):
        self.subscribed = (topics, callbacks)

    def commit(self, offsets, asynchronous):
        self.commits.append(([(o.topic, o.partition, o.offset) for o in offsets], asynchronous))


def test_offsets_are_committed_by_hand_and_synchronously(monkeypatch):
    monkeypatch.setattr(kafka, "_Consumer", RecordingConsumer)
    consumer = kafka.KafkaConsumer(Settings.from_env({"TEAMBRAIN_WORKER_CLIENT_SECRET": "x"}))
    config = consumer._consumer.config
    assert config["enable.auto.commit"] is False
    assert config["enable.auto.offset.store"] is False
    assert (config["group.id"], config["auto.offset.reset"]) == ("sensitive-data", "earliest")

    consumer.commit({("connector.changes", 2): 41})
    assert consumer._consumer.commits == [([("connector.changes", 2, 41)], False)]


def test_rebalance_callbacks_get_plain_partitions(monkeypatch):
    monkeypatch.setattr(kafka, "_Consumer", RecordingConsumer)
    consumer = kafka.KafkaConsumer(Settings.from_env({"TEAMBRAIN_WORKER_CLIENT_SECRET": "x"}))
    seen = {}
    consumer.subscribe(
        "connector.changes",
        on_assign=lambda p: seen.setdefault("assign", p),
        on_revoke=lambda p: seen.setdefault("revoke", p),
        on_lost=lambda p: seen.setdefault("lost", p),
    )
    topics, callbacks = consumer._consumer.subscribed
    assert topics == ["connector.changes"]
    for name in ("on_assign", "on_revoke", "on_lost"):
        callbacks[name](None, [TopicPartition("connector.changes", 1)])
    assert seen == {k: [("connector.changes", 1)] for k in ("assign", "revoke", "lost")}
