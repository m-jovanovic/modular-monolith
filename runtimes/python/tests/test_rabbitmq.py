"""The RabbitMQ transport against a real broker (APP_TEST_RABBITMQ_URL; verify.sh and CI start one)."""

from __future__ import annotations

import asyncio
import json
import os
import unittest
from dataclasses import dataclass, replace
from datetime import UTC, datetime
from typing import Any
from unittest.mock import patch
from uuid import UUID, uuid4

import aio_pika

from modular_monolith.common.domain import utc_now
from modular_monolith.common.event_bus import (
    EventBusConfig,
    EventBusOptions,
    EventBusRuntime,
    RabbitMqEventBus,
    RabbitMqOptions,
    Subscriptions,
    create_event_bus,
)
from modular_monolith.common.event_bus.dispatcher import SubscriptionDispatcher
from modular_monolith.common.event_bus.events import IntegrationEvent, build_topic_name
from modular_monolith.common.serialization import encode
from modular_monolith.common.telemetry import current_trace_context, trace_span

TEST_RABBITMQ_URL = os.environ.get("APP_TEST_RABBITMQ_URL", "").strip()
SKIP_REASON = "Set APP_TEST_RABBITMQ_URL to run the broker tests."


@dataclass(frozen=True)
class _StepIntegrationEvent(IntegrationEvent):
    sequence: int


def _runtime(exchange: str, url: str = TEST_RABBITMQ_URL, consumer_concurrency: int | None = None) -> EventBusRuntime:
    options = EventBusOptions(max_delivery_attempts=1)
    if consumer_concurrency is not None:
        options = replace(options, consumer_concurrency=consumer_concurrency)
    return create_event_bus(
        EventBusConfig(
            transport="RabbitMq",
            options=options,
            rabbitmq=RabbitMqOptions(connection_string=url, exchange=exchange),
        )
    )


async def _delete_topology(exchange: str, *subscriptions: str) -> None:
    """Run after the last bus stop, including tests that restart it or leave dead letters."""
    async with await aio_pika.connect(TEST_RABBITMQ_URL) as connection:
        channel = await connection.channel()
        for name in subscriptions:
            await channel.queue_delete(name)
            await channel.queue_delete(f"{name}.dead-letter")
        await channel.exchange_delete(exchange)
        await channel.exchange_delete(f"{exchange}.dead-letter")


@unittest.skipUnless(TEST_RABBITMQ_URL, SKIP_REASON)
class RabbitMqConsumerConcurrencyTests(unittest.IsolatedAsyncioTestCase):
    async def test_one_queue_is_consumed_by_consumer_concurrency_deliveries_at_a_time(self) -> None:
        concurrency, total = 3, 9
        run = uuid4().hex
        subscription = f"rabbitmq-concurrency-test.{run}"
        exchange = f"concurrency-test-{run}"
        self.addAsyncCleanup(_delete_topology, exchange, subscription)
        runtime = _runtime(exchange, consumer_concurrency=concurrency)
        # The barrier opens only for `concurrency` handlers that are inside the handler at the same time.
        together = asyncio.Barrier(concurrency)
        handled: list[int] = []
        all_handled = asyncio.Event()
        in_flight = peak = 0

        async def _handler(ev: _StepIntegrationEvent) -> None:
            nonlocal in_flight, peak
            in_flight += 1
            peak = max(peak, in_flight)
            try:
                await together.wait()
                handled.append(ev.sequence)
                if len(handled) == total:
                    all_handled.set()
            finally:
                in_flight -= 1

        runtime.subscriptions.subscribe(_StepIntegrationEvent, subscription, "StepHandler", _handler)
        await runtime.bus.start()
        try:
            # Concurrent publishers share the one confirm channel.
            await asyncio.wait_for(
                asyncio.gather(
                    *(runtime.bus.publish(_StepIntegrationEvent(uuid4(), utc_now(), index)) for index in range(total))
                ),
                15,
            )
            await asyncio.wait_for(all_handled.wait(), 15)
            self.assertEqual(list(range(total)), sorted(handled))
            # The prefetch count caps what the broker hands out, so never more than `concurrency` at once.
            self.assertEqual(concurrency, peak)
            self.assertTrue(await runtime.diagnostics.wait_for_idle(10))
            snap = await runtime.diagnostics.snapshot()
            self.assertEqual((total, total, 0), (snap.total_published, snap.total_delivered, snap.total_dead_lettered))
            self.assertEqual(0, snap.subscriptions[0].pending_messages)
        finally:
            await runtime.bus.stop()


async def _until_dead_letters(bus: Any, subscription: str, count: int) -> None:
    async with asyncio.timeout(15):
        while await bus.dead_letter_count(subscription) != count:
            await asyncio.sleep(0.02)


@unittest.skipUnless(TEST_RABBITMQ_URL, SKIP_REASON)
class RabbitMqRedriveTests(unittest.IsolatedAsyncioTestCase):
    async def test_redriving_moves_a_message_once_and_only_to_the_subscription_that_failed(self) -> None:
        run = uuid4().hex
        healthy, failing = f"redrive-test.{run}.ok", f"redrive-test.{run}.fails"
        exchange = f"redrive-test-{run}"
        self.addAsyncCleanup(_delete_topology, exchange, healthy, failing)
        runtime = _runtime(exchange)
        bus, diagnostics = runtime.bus, runtime.diagnostics
        delivered: list[UUID] = []
        attempted: list[UUID] = []
        recovered: asyncio.Queue[UUID] = asyncio.Queue()
        broken = True

        async def _healthy(ev: _StepIntegrationEvent) -> None:
            delivered.append(ev.id)

        async def _failing(ev: _StepIntegrationEvent) -> None:
            attempted.append(ev.id)
            if broken:
                raise RuntimeError("fails until it is fixed")
            recovered.put_nowait(ev.id)

        runtime.subscriptions.subscribe(_StepIntegrationEvent, healthy, "HealthyHandler", _healthy)
        runtime.subscriptions.subscribe(_StepIntegrationEvent, failing, "FailingHandler", _failing)
        await bus.start()
        try:
            event = _StepIntegrationEvent(uuid4(), utc_now(), 1)
            with self.assertLogs("modular_monolith.event_bus", level="ERROR"):
                await bus.publish(event)
                await _until_dead_letters(bus, failing, 1)
                self.assertTrue(await diagnostics.wait_for_idle(10))
                rows = {s.subscription_name: s for s in (await diagnostics.snapshot()).subscriptions}
                self.assertEqual(1, rows[failing].dead_letter_queue_messages)
                self.assertEqual(0, rows[healthy].dead_letter_queue_messages)

                # It fails again and comes back to the dead-letter queue, but it was moved only once.
                self.assertEqual(1, await diagnostics.redrive(failing))
                async with asyncio.timeout(15):
                    while len(attempted) < 2:
                        await asyncio.sleep(0.02)
                await _until_dead_letters(bus, failing, 1)
            broken = False
            self.assertEqual(1, await diagnostics.redrive(failing))
            self.assertEqual(event.id, await asyncio.wait_for(recovered.get(), 15))
            self.assertTrue(await diagnostics.wait_for_idle(10))
            self.assertEqual([event.id] * 3, attempted)
            self.assertEqual([event.id], delivered)
            self.assertEqual([], diagnostics.dead_letters())
            self.assertEqual(0, await diagnostics.redrive(failing))
        finally:
            await bus.stop()

    async def test_a_redriven_copy_keeps_its_properties_and_a_failure_keeps_the_dead_letter(self) -> None:
        name = f"redrive-test.{uuid4().hex}.copy"
        options = RabbitMqOptions(connection_string=TEST_RABBITMQ_URL, exchange=f"{name}.exchange")
        self.addAsyncCleanup(_delete_topology, options.exchange, name)
        bus = RabbitMqEventBus(options, Subscriptions(), SubscriptionDispatcher(EventBusOptions()))
        await bus.start()
        connection = await aio_pika.connect(TEST_RABBITMQ_URL)
        try:
            channel = await connection.channel()
            dead_letters = await channel.declare_queue(f"{name}.dead-letter", durable=True)
            await channel.default_exchange.publish(
                aio_pika.Message(
                    body=b'{"kept": true}',
                    message_id="message-1",
                    type="topic-1",
                    content_type="application/json",
                    delivery_mode=aio_pika.DeliveryMode.PERSISTENT,
                    timestamp=datetime(2026, 1, 2, 3, 4, 5, tzinfo=UTC),
                    headers={"traceparent": "00-trace", "x-first-death-queue": name},
                ),
                routing_key=dead_letters.name,
            )

            # The subscription's queue is missing: nothing moves and nothing is lost.
            with (
                self.assertLogs("modular_monolith.event_bus.rabbitmq", level="ERROR"),
                self.assertRaises(aio_pika.exceptions.ChannelNotFoundEntity),
            ):
                await bus.redrive(name)
            self.assertEqual(1, await bus.dead_letter_count(name))

            queue = await channel.declare_queue(name, durable=True)
            self.assertEqual(1, await bus.redrive(name))
            self.assertEqual(0, await bus.dead_letter_count(name))
            copy = await queue.get()
            await copy.ack()
            self.assertEqual(
                (b'{"kept": true}', "message-1", "topic-1", "application/json"),
                (copy.body, copy.message_id, copy.type, copy.content_type),
            )
            self.assertEqual(aio_pika.DeliveryMode.PERSISTENT, copy.delivery_mode)
            self.assertEqual(datetime(2026, 1, 2, 3, 4, 5, tzinfo=UTC), copy.timestamp)
            self.assertEqual({"traceparent": "00-trace"}, copy.headers)
        finally:
            await connection.close()
            await bus.stop()


@unittest.skipUnless(TEST_RABBITMQ_URL, SKIP_REASON)
class RabbitMqDeliveryTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        run = uuid4().hex
        self.topic = build_topic_name(_StepIntegrationEvent)
        self.exchange, self.subscription = f"delivery-test-{run}", f"delivery-test.{run}"
        self.addAsyncCleanup(_delete_topology, self.exchange, self.subscription)
        self.runtime = _runtime(self.exchange)
        self.addAsyncCleanup(self.runtime.bus.stop)
        connection = await aio_pika.connect(TEST_RABBITMQ_URL)
        self.addAsyncCleanup(connection.close)
        self.connection = connection
        self.channel = await connection.channel()

    def _event(self, sequence: int) -> Any:
        return _StepIntegrationEvent(uuid4(), utc_now(), sequence)

    def _subscribe(self, handler: Any) -> None:
        self.runtime.subscriptions.subscribe(_StepIntegrationEvent, self.subscription, "StepHandler", handler)

    async def test_cleanup_removes_only_this_runs_durable_topology(self) -> None:
        async def consume(_event: _StepIntegrationEvent) -> None: ...

        self._subscribe(consume)
        await self.runtime.bus.start()
        await self.runtime.bus.stop()
        untouched = await self.channel.declare_queue(exclusive=True)
        await _delete_topology(self.exchange, self.subscription)
        await self.channel.get_queue(untouched.name)
        for suffix in ("", ".dead-letter"):
            for method, name in (("get_queue", self.subscription), ("get_exchange", self.exchange)):
                # A missing passive declaration closes its channel.
                async with self.connection.channel() as probe:
                    with self.assertRaises(aio_pika.exceptions.ChannelNotFoundEntity):
                        await getattr(probe, method)(name + suffix)

    async def test_publish_requires_a_route_only_when_subscribers_exist(self) -> None:
        class OptionalIntegrationEvent(IntegrationEvent):
            pass

        handled: asyncio.Queue[Any] = asyncio.Queue()
        self._subscribe(handled.put)
        bus = self.runtime.bus
        await bus.start()
        queue = await self.channel.get_queue(self.subscription)
        await queue.unbind(self.exchange, routing_key=self.topic)
        event = self._event(1)
        with self.assertRaises(aio_pika.exceptions.DeliveryError):
            await bus.publish(event)
        await bus.publish(OptionalIntegrationEvent(uuid4(), utc_now()))
        await queue.bind(self.exchange, routing_key=self.topic)
        await bus.publish(event)
        self.assertEqual(event, await asyncio.wait_for(handled.get(), 15))

    async def test_an_unreadable_message_is_dead_lettered_and_the_next_one_is_handled(self) -> None:
        handled: asyncio.Queue[Any] = asyncio.Queue()
        self._subscribe(handled.put)
        await self.runtime.bus.start()
        exchange = await self.channel.get_exchange(self.exchange)
        unreadable = (b"not json", b"[]", b'{"id": "not-a-uuid"}')
        with self.assertLogs("modular_monolith.event_bus.rabbitmq", level="ERROR") as logs:
            for body in unreadable:
                await exchange.publish(aio_pika.Message(body=body), routing_key=self.topic)
            await _until_dead_letters(self.runtime.bus, self.subscription, len(unreadable))
        self.assertEqual(len(unreadable), sum("received an unreadable message" in line for line in logs.output))

        event = self._event(1)
        await self.runtime.bus.publish(event)
        self.assertEqual(event, await asyncio.wait_for(handled.get(), 15))
        # An unreadable message never reached a handler, so there is nothing to replay from memory.
        self.assertEqual([], self.runtime.diagnostics.dead_letters())

    async def test_the_handler_continues_the_trace_of_the_publisher(self) -> None:
        traces: asyncio.Queue[str | None] = asyncio.Queue()

        async def _handler(_ev: Any) -> None:
            context = current_trace_context()
            traces.put_nowait(context.trace_id if context else None)

        self._subscribe(_handler)
        await self.runtime.bus.start()
        with trace_span("test") as span:
            await self.runtime.bus.publish(self._event(1))
        self.assertEqual(span.trace_id, await asyncio.wait_for(traces.get(), 15))

    async def test_stop_waits_for_the_delivery_in_flight(self) -> None:
        entered, release = asyncio.Event(), asyncio.Event()
        handled: list[int] = []

        async def _handler(ev: Any) -> None:
            entered.set()
            await release.wait()
            handled.append(ev.sequence)

        self._subscribe(_handler)
        bus = self.runtime.bus
        await bus.start()
        await bus.publish(self._event(1))
        await asyncio.wait_for(entered.wait(), 15)

        stopping = asyncio.create_task(bus.stop())
        await asyncio.sleep(0.1)
        self.assertFalse(stopping.done())
        release.set()
        await asyncio.wait_for(stopping, 15)
        self.assertEqual([1], handled)
        queue = await self.channel.declare_queue(self.subscription, passive=True)
        self.assertEqual(0, queue.declaration_result.message_count, "the finished delivery was acked before closing")

        with self.assertRaisesRegex(RuntimeError, "not connected"):
            await bus.publish(self._event(2))
        self.assertEqual(0, await bus.pending_count(self.subscription))

    async def test_a_message_published_while_nobody_consumes_is_delivered_after_the_restart(self) -> None:
        handled: asyncio.Queue[Any] = asyncio.Queue()
        self._subscribe(handled.put)
        bus = self.runtime.bus
        await bus.start()
        await bus.stop()
        event = self._event(7)
        exchange = await self.channel.get_exchange(self.exchange)
        await exchange.publish(aio_pika.Message(body=json.dumps(encode(event)).encode()), routing_key=self.topic)
        await bus.start()
        self.assertEqual(event, await asyncio.wait_for(handled.get(), 15))


class RabbitMqUnavailableTests(unittest.IsolatedAsyncioTestCase):
    @unittest.skipUnless(TEST_RABBITMQ_URL, SKIP_REASON)
    async def test_startup_waits_for_a_broker_that_is_not_up_yet(self) -> None:
        exchange = f"unavailable-test-{uuid4().hex}"
        self.addAsyncCleanup(_delete_topology, exchange)
        runtime = _runtime(exchange)
        connect = aio_pika.connect_robust
        attempts = 0

        async def _second_time_lucky(*args: Any, **kwargs: Any) -> Any:
            nonlocal attempts
            attempts += 1
            if attempts == 1:
                raise ConnectionRefusedError("not up yet")
            return await connect(*args, **kwargs)

        with (
            patch.object(aio_pika, "connect_robust", _second_time_lucky),
            self.assertLogs("modular_monolith.event_bus.rabbitmq", "WARNING") as logs,
        ):
            await runtime.bus.start()
        self.addAsyncCleanup(runtime.bus.stop)
        self.assertEqual(2, attempts)
        self.assertIn("RabbitMQ is unreachable; retrying", logs.output[0])
        # Starting a started bus opens no second connection.
        connection = runtime.bus._connection
        await runtime.bus.start()
        self.assertIs(connection, runtime.bus._connection)

    async def test_a_bus_that_is_not_connected_refuses_to_publish_and_reports_empty_queues(self) -> None:
        bus = _runtime(f"unavailable-test-{uuid4().hex}", url="amqp://localhost").bus
        # The outbox keeps the message and retries it: publish must raise, never drop it.
        with self.assertRaisesRegex(RuntimeError, "not connected"):
            await bus.publish(_StepIntegrationEvent(uuid4(), utc_now(), 1))
        self.assertEqual((0, 0), (await bus.pending_count("any"), await bus.dead_letter_count("any")))
        with self.assertLogs("modular_monolith.event_bus.rabbitmq", "ERROR"), self.assertRaises(RuntimeError):
            await bus.redrive("any")
        await bus.stop()
