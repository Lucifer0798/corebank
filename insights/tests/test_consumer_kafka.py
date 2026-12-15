"""The consumer against a real Kafka broker.

test_consumer.py proves what _run does with each message using a stand-in for the Kafka client.
What only a real broker shows is that this is how the real client behaves: that a message which
is not JSON reaches _run as bytes it can skip, rather than raising out of the client's own
iterator, which is what used to end the consumer for good; and that offsets really are committed,
so a restart carries on after what was handled instead of from the start. And that it reads
messages compressed the way CoreBank compresses them: CoreBank's producer uses zstd, which the
Kafka client can only decompress with an optional library, and without it every real event
stopped the consumer while this file's own uncompressed messages went through.

The store and categoriser are stand-ins; what is stored is test_store.py's concern.
"""

from __future__ import annotations

import asyncio
import base64
import json
import re
import socket
import uuid
from pathlib import Path

import pytest
from aiokafka import AIOKafkaProducer
from prometheus_client import REGISTRY
from testcontainers.core.container import DockerContainer
from testcontainers.core.waiting_utils import wait_for_logs

from app.consumer import TransactionConsumer


def _free_port() -> int:
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        return probe.getsockname()[1]


@pytest.fixture(scope="module")
def kafka():
    # The same image CoreBank's own integration test uses. Bound to the same port inside and out,
    # so the address the broker advertises is the one this test can reach.
    port = _free_port()
    container = (
        DockerContainer("apache/kafka:4.3.1")
        .with_bind_ports(port, port)
        .with_env("KAFKA_NODE_ID", "1")
        .with_env("KAFKA_PROCESS_ROLES", "broker,controller")
        .with_env("KAFKA_LISTENERS", f"PLAINTEXT://:{port},CONTROLLER://:9093")
        .with_env("KAFKA_ADVERTISED_LISTENERS", f"PLAINTEXT://localhost:{port}")
        .with_env("KAFKA_CONTROLLER_LISTENER_NAMES", "CONTROLLER")
        .with_env("KAFKA_LISTENER_SECURITY_PROTOCOL_MAP", "CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT")
        .with_env("KAFKA_CONTROLLER_QUORUM_VOTERS", "1@localhost:9093")
        .with_env("KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR", "1")
        .with_env("KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR", "1")
        .with_env("KAFKA_TRANSACTION_STATE_LOG_MIN_ISR", "1")
        .with_env("KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS", "0")
    )
    with container:
        wait_for_logs(container, "Kafka Server started", timeout=120)
        container.bootstrap_servers = f"localhost:{port}"
        yield container


@pytest.fixture(scope="module")
def bootstrap_servers(kafka):
    return kafka.bootstrap_servers


# Where CoreBank's outbox relay sets how it compresses what it publishes.
PRODUCER_CONFIG = (Path(__file__).resolve().parents[2]
                   / "src/main/java/com/corebank/config/KafkaProducerConfig.java")


def corebank_compression() -> str:
    found = re.search(r'COMPRESSION_TYPE\s*=\s*"([a-z0-9]+)"', PRODUCER_CONFIG.read_text(encoding="utf-8"))
    assert found, f"no COMPRESSION_TYPE in {PRODUCER_CONFIG}"
    return found.group(1)


class _Store:
    def __init__(self) -> None:
        self.references: list[str] = []

    async def upsert_entry(self, **row):
        self.references.append(row["reference"])


class _Categoriser:
    def categorise(self, description):
        return "SHOPPING", 0.5


def _event(reference: str) -> bytes:
    return json.dumps({
        "reference": reference, "type": "DEPOSIT", "amount": "5.00", "currency": "INR",
        "description": "coffee", "postedAt": "2026-11-18T10:00:00Z",
        "legs": [{"accountNumber": "100100000001", "direction": "CREDIT", "amount": "5.00"}],
    }).encode()


async def _publish(bootstrap_servers: str, topic: str, *values: bytes) -> None:
    producer = AIOKafkaProducer(bootstrap_servers=bootstrap_servers)
    await producer.start()
    try:
        for value in values:
            # One partition, so the order below is the order consumed.
            await producer.send_and_wait(topic, value, partition=0)
    finally:
        await producer.stop()


async def _until(condition, seconds: float = 30) -> None:
    deadline = asyncio.get_running_loop().time() + seconds
    while not condition():
        if asyncio.get_running_loop().time() > deadline:
            raise AssertionError("timed out waiting")
        await asyncio.sleep(0.2)


def _consumer(bootstrap_servers, topic, group, store):
    return TransactionConsumer(bootstrap_servers=bootstrap_servers, topic=topic, group_id=group,
                               store=store, categoriser=_Categoriser())


async def test_a_malformed_message_does_not_stop_it(bootstrap_servers):
    topic, group = f"insights-test-{uuid.uuid4().hex}", f"insights-test-{uuid.uuid4().hex}"
    await _publish(bootstrap_servers, topic, _event("TXN-BEFORE"), b"not json {", _event("TXN-AFTER"))
    stored_before = _counted("stored")
    malformed_before = _counted("malformed")

    store = _Store()
    consumer = _consumer(bootstrap_servers, topic, group, store)
    await consumer.start()
    try:
        await _until(lambda: "TXN-AFTER" in store.references)
        assert store.references == ["TXN-BEFORE", "TXN-AFTER"]
        assert consumer.is_running
        # And Prometheus is told: two stored, one skipped as malformed.
        assert _counted("stored") - stored_before == 2
        assert _counted("malformed") - malformed_before == 1
    finally:
        await consumer.stop()


async def test_it_reads_messages_compressed_the_way_corebank_compresses_them(kafka):
    # Published by Kafka's own console producer, a Java client like CoreBank's, with CoreBank's
    # codec, read from its source so a change there is tested here.
    codec = corebank_compression()
    topic, group = f"insights-test-{uuid.uuid4().hex}", f"insights-test-{uuid.uuid4().hex}"
    lines = base64.b64encode(_event("TXN-COMPRESSED") + b"\n").decode()
    exit_code, output = kafka.exec(["sh", "-c",
        f"echo {lines} | base64 -d | /opt/kafka/bin/kafka-console-producer.sh"
        f" --bootstrap-server localhost:{kafka.bootstrap_servers.rsplit(':', 1)[1]}"
        f" --topic {topic} --compression-codec {codec}"])
    assert exit_code == 0, output

    store = _Store()
    consumer = _consumer(kafka.bootstrap_servers, topic, group, store)
    await consumer.start()
    try:
        await _until(lambda: "TXN-COMPRESSED" in store.references or not consumer.is_running)
        assert consumer.is_running, f"the consumer stopped on a {codec}-compressed message"
        assert store.references == ["TXN-COMPRESSED"]
    finally:
        await consumer.stop()


class _HeldStore(_Store):
    """Holds the first event in the store until released, the way a slow write would."""

    def __init__(self) -> None:
        super().__init__()
        self.holding = asyncio.Event()
        self.release = asyncio.Event()

    async def upsert_entry(self, **row):
        if not self.release.is_set():
            self.holding.set()
            await self.release.wait()
        await super().upsert_entry(**row)


async def test_it_carries_on_after_kafka_evicts_it_mid_event(kafka):
    # What stopped insights on 2026-12-10. Kafka, starved of memory, stalled for longer than the
    # consumer's session; once it woke, it evicted the consumer, and the commit after the event
    # being stored was refused with CommitFailedError. Frozen here with docker pause, and the event
    # finished the moment Kafka wakes, inside the window before the consumer rejoins.
    topic, group = f"insights-test-{uuid.uuid4().hex}", f"insights-test-{uuid.uuid4().hex}"
    await _publish(kafka.bootstrap_servers, topic, _event("TXN-HELD"), _event("TXN-NEXT"))

    store = _HeldStore()
    consumer = _consumer(kafka.bootstrap_servers, topic, group, store)
    await consumer.start()
    try:
        await asyncio.wait_for(store.holding.wait(), 30)
        container = kafka.get_wrapped_container()
        container.pause()
        try:
            # Twice the default 10-second session.
            await asyncio.sleep(20)
        finally:
            container.unpause()
        store.release.set()

        await _until(lambda: "TXN-NEXT" in store.references or not consumer.is_running, 60)
        assert consumer.is_running, f"the consumer stopped: {consumer._task.exception()!r}"
        # TXN-HELD may be stored twice, handed over again after the refused commit: an upsert.
        assert set(store.references) == {"TXN-HELD", "TXN-NEXT"}
    finally:
        await consumer.stop()


def _counted(outcome: str) -> float:
    return REGISTRY.get_sample_value("insights_events_total", {"outcome": outcome}) or 0.0


async def test_a_restart_carries_on_after_what_was_handled(bootstrap_servers):
    topic, group = f"insights-test-{uuid.uuid4().hex}", f"insights-test-{uuid.uuid4().hex}"
    await _publish(bootstrap_servers, topic, _event("TXN-1"), b"not json {")

    first = _Store()
    consumer = _consumer(bootstrap_servers, topic, group, first)
    await consumer.start()
    try:
        await _until(lambda: "TXN-1" in first.references)
        # Long enough for the malformed message behind it to be skipped and committed too.
        await asyncio.sleep(2)
    finally:
        await consumer.stop()

    await _publish(bootstrap_servers, topic, _event("TXN-2"))
    second = _Store()
    consumer = _consumer(bootstrap_servers, topic, group, second)
    await consumer.start()
    try:
        await _until(lambda: "TXN-2" in second.references)
        # Neither TXN-1 again nor the malformed message: both were committed before the restart.
        assert second.references == ["TXN-2"]
        assert consumer.is_running
    finally:
        await consumer.stop()
