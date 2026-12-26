from __future__ import annotations

import asyncio
import logging
from dataclasses import dataclass
from typing import Any

import aio_pika
from aio_pika.abc import AbstractChannel, AbstractIncomingMessage, AbstractRobustConnection

from modular_monolith.common.event_bus.dispatcher import SubscriptionDispatcher
from modular_monolith.common.event_bus.events import IntegrationEvent, build_topic_name
from modular_monolith.common.event_bus.subscriptions import Subscription, Subscriptions
from modular_monolith.common.serialization import encode, from_json, to_json
from modular_monolith.common.telemetry import trace_span

logger = logging.getLogger("modular_monolith.event_bus.rabbitmq")

REDRIVE_CONFIRM_TIMEOUT_SECONDS = 10.0


@dataclass(frozen=True)
class RabbitMqOptions:
    connection_string: str = "amqp://guest:guest@localhost:5672/"
    exchange: str = "integration-events"


class RabbitMqEventBus:
    """Publishes to a durable topic exchange (routing key = topic) with publisher confirms and consumes one
    durable queue per subscription, `consumer_concurrency` deliveries at a time. A delivery that exhausts
    its attempts is nacked into the subscription's dead-letter queue."""

    transport_name = "rabbitmq"

    def __init__(
        self,
        options: RabbitMqOptions,
        subscriptions: Subscriptions,
        dispatcher: SubscriptionDispatcher,
    ) -> None:
        self._options = options
        self._subscriptions = subscriptions
        self._dispatcher = dispatcher
        self._connection: AbstractRobustConnection | None = None
        self._publish_channel: AbstractChannel | None = None
        self._exchange: aio_pika.abc.AbstractExchange | None = None
        self._consumers: list[tuple[aio_pika.abc.AbstractQueue, str]] = []
        self._unacked: dict[str, int] = {}

    @property
    def _dead_letter_exchange(self) -> str:
        return f"{self._options.exchange}.dead-letter"

    async def start(self) -> None:
        if self._connection is not None:
            return
        deadline = asyncio.get_running_loop().time() + 30
        while True:
            try:
                self._connection = await aio_pika.connect_robust(
                    self._options.connection_string, client_properties={"connection_name": "modular-monolith"}
                )
                break
            except (OSError, aio_pika.exceptions.AMQPConnectionError) as exc:
                if asyncio.get_running_loop().time() > deadline:
                    raise
                logger.warning("RabbitMQ is unreachable; retrying in 2s: %s", exc)
                await asyncio.sleep(2)
        channel = await self._connection.channel(publisher_confirms=True, on_return_raises=True)
        self._publish_channel = channel
        # Publish only after every subscription queue exists, so no event is routed to nowhere.
        self._exchange = await channel.declare_exchange(
            self._options.exchange, aio_pika.ExchangeType.TOPIC, durable=True
        )
        dead_letters = await channel.declare_exchange(
            self._dead_letter_exchange, aio_pika.ExchangeType.DIRECT, durable=True
        )
        for sub in self._subscriptions.all():
            dlq = await channel.declare_queue(f"{sub.name}.dead-letter", durable=True)
            await dlq.bind(dead_letters, routing_key=sub.name)
            queue = await channel.declare_queue(
                sub.name,
                durable=True,
                arguments={"x-dead-letter-exchange": self._dead_letter_exchange, "x-dead-letter-routing-key": sub.name},
            )
            await queue.bind(self._exchange, routing_key=sub.topic_name)
        for sub in self._subscriptions.all():
            await self._consume(sub)
        logger.info(
            "RabbitMQ event bus consuming %d subscriptions on exchange %s.",
            len(self._subscriptions.all()),
            self._options.exchange,
        )

    async def stop(self) -> None:
        """Stops taking new deliveries, lets in-flight handlers ack (bounded), then closes the connection."""
        for queue, tag in self._consumers:
            try:
                await queue.cancel(tag)
            except Exception as exc:  # the channel may already be closed
                logger.debug("Cancelling consumer %s failed: %s", tag, exc)
        self._consumers.clear()
        loop = asyncio.get_running_loop()
        deadline = loop.time() + 5
        while any(n > 0 for n in self._unacked.values()) and loop.time() < deadline:
            await asyncio.sleep(0.02)
        if self._connection is not None:
            await self._connection.close()
        self._connection = None
        self._publish_channel = None
        self._exchange = None

    async def publish(self, integration_event: IntegrationEvent) -> None:
        if self._exchange is None:
            raise RuntimeError("RabbitMQ is not connected.")
        topic_name = build_topic_name(type(integration_event))
        self._dispatcher.record_published(topic_name)
        with trace_span(
            f"publish {topic_name}",
            kind=4,
            attributes={
                "messaging.system": self.transport_name,
                "messaging.destination.name": topic_name,
                "messaging.message.id": str(integration_event.id),
            },
        ) as span:
            message = aio_pika.Message(
                body=to_json(encode(integration_event)).encode("utf-8"),
                message_id=str(integration_event.id),
                type=topic_name,
                content_type="application/json",
                delivery_mode=aio_pika.DeliveryMode.PERSISTENT,
                headers={"traceparent": span.to_traceparent()},
            )
            await self._exchange.publish(
                message, routing_key=topic_name, mandatory=bool(self._subscriptions.for_topic(topic_name))
            )

    async def pending_count(self, subscription_name: str) -> int:
        """The subscription queue's ready messages plus the ones this process holds unacked."""
        return self._unacked.get(subscription_name, 0) + await self._queue_depth(subscription_name)

    async def dead_letter_count(self, subscription_name: str) -> int:
        return await self._queue_depth(f"{subscription_name}.dead-letter")

    async def redrive(self, subscription_name: str) -> int:
        """Publishes each dead letter to the subscription's own queue (not to its topic, which would reach
        every subscriber) and acks it once the broker has the copy. If anything fails in between, the message
        is still in the dead-letter queue; at worst it is delivered twice, which the inbox ignores."""
        moved = 0
        try:
            if self._connection is None:
                raise RuntimeError("RabbitMQ is not connected.")
            # A plain channel: a robust one would wait for a lost connection to come back instead of failing.
            async with aio_pika.Channel(self._connection, on_return_raises=True) as channel:
                source = await channel.declare_queue(f"{subscription_name}.dead-letter", passive=True)
                await channel.declare_queue(subscription_name, passive=True)
                # Only what is there now: a message that fails again comes back to this queue.
                for _ in range(source.declaration_result.message_count or 0):
                    message = await source.get(fail=False)
                    if message is None:
                        break
                    copy = aio_pika.Message(
                        body=message.body,
                        message_id=message.message_id,
                        type=message.type,
                        content_type=message.content_type,
                        delivery_mode=aio_pika.DeliveryMode.PERSISTENT,
                        timestamp=message.timestamp,
                        headers={k: v for k, v in message.headers.items() if k == "traceparent"},
                    )
                    # Returns once the broker has confirmed the copy; raises if it refuses or cannot route it.
                    await channel.default_exchange.publish(
                        copy, routing_key=subscription_name, timeout=REDRIVE_CONFIRM_TIMEOUT_SECONDS
                    )
                    await message.ack()
                    moved += 1
        except Exception as exc:
            logger.error("Redriving %s failed after %d messages: %s", subscription_name, moved, exc)
            raise
        return moved

    async def _queue_depth(self, queue_name: str) -> int:
        """The queue's ready messages, or zero while the broker is unreachable."""
        if self._connection is None:
            return 0
        try:
            async with self._connection.channel() as inspect:
                queue = await inspect.declare_queue(queue_name, passive=True)
                return int(queue.declaration_result.message_count or 0)
        except Exception:
            return 0

    async def _consume(self, sub: Subscription) -> None:
        assert self._connection is not None
        channel = await self._connection.channel()
        # The client runs every delivery as its own task, so the prefetch count is the number of deliveries
        # of this queue handled at the same time; each one is acked when its own handler has committed.
        await channel.set_qos(prefetch_count=self._dispatcher.options.consumer_concurrency)
        queue = await channel.declare_queue(sub.name, passive=True)

        async def on_message(message: AbstractIncomingMessage) -> None:
            self._unacked[sub.name] = self._unacked.get(sub.name, 0) + 1
            try:
                delivered = await self._handle(sub, message)
                try:
                    if delivered:
                        await message.ack()
                    else:
                        await message.nack(requeue=False)
                except Exception as exc:
                    # The channel closed mid-delivery: the broker redelivers, and the inbox skips duplicates.
                    logger.warning("Subscription %s could not settle message %s: %s", sub.name, message.message_id, exc)
            finally:
                self._unacked[sub.name] -= 1

        tag = await queue.consume(on_message)
        self._consumers.append((queue, tag))

    async def _handle(self, sub: Subscription, message: AbstractIncomingMessage) -> bool:
        try:
            data: Any = from_json(message.body)
            event = sub.decode(data)
        except Exception as exc:
            logger.error("Subscription %s received an unreadable message; dead-lettered: %s", sub.name, exc)
            return False
        header = (message.headers or {}).get("traceparent")
        if isinstance(header, bytes):
            header = header.decode("ascii", errors="replace")
        trace_parent = header if isinstance(header, str) else None
        return await self._dispatcher.deliver(sub, event, trace_parent, self.transport_name)
