from __future__ import annotations

import asyncio
import logging
from collections.abc import Awaitable, Callable
from dataclasses import dataclass, replace
from datetime import datetime
from types import MappingProxyType
from uuid import NAMESPACE_URL, UUID, uuid5

from modular_monolith.common.application import (
    DeadLetterItem,
    EventBusDiagnosticsSnapshot,
    IntegrationEvent,
    TopicSubscriptionTelemetry,
    current_traceparent,
    outbox_delivery,
    trace_span,
)
from modular_monolith.common.domain import utc_now

logger = logging.getLogger("modular_monolith.event_bus")

HandlerCallable = Callable[[IntegrationEvent], Awaitable[None]]


def build_topic_name(event_type: type[IntegrationEvent] | str) -> str:
    raw = event_type if isinstance(event_type, str) else event_type.__name__
    suffix = "IntegrationEvent"
    if raw.endswith(suffix) and len(raw) > len(suffix):
        raw = raw[: -len(suffix)]
    parts: list[str] = []
    for idx, ch in enumerate(raw):
        if idx > 0 and ch.isupper():
            parts.append("-")
        parts.append(ch.lower())
    return "".join(parts)


@dataclass(frozen=True)
class IntegrationEventEnvelope:
    event: IntegrationEvent
    topic_name: str
    trace_parent: str | None
    published_at_utc: datetime
    acknowledged: asyncio.Future[None] | None = None


class SubscriptionChannel:
    def __init__(
        self,
        event_type: type[IntegrationEvent],
        topic_name: str,
        subscription_name: str,
        handler_type_name: str,
        handler_fn: HandlerCallable,
        capacity: int,
    ) -> None:
        self.event_type = event_type
        self.topic_name = topic_name
        self.subscription_name = subscription_name
        self.handler_type_name = handler_type_name
        self.handler_fn = handler_fn
        self.queue: asyncio.Queue[IntegrationEventEnvelope] = asyncio.Queue(maxsize=max(16, capacity))
        self.delivered_count = 0
        self.retried_count = 0
        self.dead_lettered_count = 0

    @property
    def pending_count(self) -> int:
        return self.queue.qsize()


@dataclass(frozen=True)
class _RegistrationDescriptor:
    event_type: type[IntegrationEvent]
    topic_name: str
    subscription_name: str
    handler_type_name: str
    handler_fn: HandlerCallable


@dataclass(frozen=True)
class _StoredDeadLetter:
    item: DeadLetterItem
    channel: SubscriptionChannel
    envelope: IntegrationEventEnvelope


class TopicSubscriptionRegistry:
    def __init__(self) -> None:
        self._descriptors: list[_RegistrationDescriptor] = []
        self._routes: MappingProxyType[type[IntegrationEvent], tuple[SubscriptionChannel, ...]] | None = None
        self._all_channels: tuple[SubscriptionChannel, ...] = ()

    def subscribe(
        self,
        event_type: type[IntegrationEvent],
        subscription_name: str,
        handler_type_name: str,
        handler_fn: HandlerCallable,
    ) -> None:
        clean_name = subscription_name.strip()
        if not clean_name:
            raise ValueError("subscription_name is required.")
        if self._routes is not None:
            raise RuntimeError(
                f"Cannot register subscription '{clean_name}' after the EventBus routing table has been frozen."
            )
        for existing in self._descriptors:
            if existing.event_type is event_type and existing.subscription_name.lower() == clean_name.lower():
                return
        self._descriptors.append(
            _RegistrationDescriptor(
                event_type=event_type,
                topic_name=build_topic_name(event_type),
                subscription_name=clean_name,
                handler_type_name=handler_type_name,
                handler_fn=handler_fn,
            )
        )

    def ensure_frozen(self, channel_capacity: int) -> tuple[SubscriptionChannel, ...]:
        if self._routes is not None:
            return self._all_channels

        channels = tuple(
            SubscriptionChannel(
                event_type=d.event_type,
                topic_name=d.topic_name,
                subscription_name=d.subscription_name,
                handler_type_name=d.handler_type_name,
                handler_fn=d.handler_fn,
                capacity=channel_capacity,
            )
            for d in self._descriptors
        )
        grouped: dict[type[IntegrationEvent], list[SubscriptionChannel]] = {}
        for ch in channels:
            grouped.setdefault(ch.event_type, []).append(ch)

        self._all_channels = channels
        self._routes = MappingProxyType({k: tuple(v) for k, v in grouped.items()})
        return self._all_channels

    def get_subscriptions_for(
        self, event_type: type[IntegrationEvent], channel_capacity: int
    ) -> tuple[SubscriptionChannel, ...]:
        self.ensure_frozen(channel_capacity)
        assert self._routes is not None
        return self._routes.get(event_type, ())


class ChannelEventBus:
    def __init__(
        self,
        registry: TopicSubscriptionRegistry,
        channel_capacity: int = 1024,
        max_delivery_attempts: int = 3,
        initial_retry_delay_ms: int = 75,
    ) -> None:
        self._registry = registry
        self._channel_capacity = max(16, channel_capacity)
        self._max_delivery_attempts = max(1, max_delivery_attempts)
        self._initial_retry_delay_ms = max(1, initial_retry_delay_ms)
        self._dead_letters: dict[UUID, _StoredDeadLetter] = {}
        self._total_published = 0
        self._active_in_flight = 0
        self._tasks: list[asyncio.Task[None]] = []

    async def start(self) -> None:
        if self._tasks:
            return
        channels = self._registry.ensure_frozen(self._channel_capacity)
        for ch in channels:
            task = asyncio.create_task(self._consume_loop(ch), name=f"modular-monolith-bus-{ch.subscription_name}")
            self._tasks.append(task)

    async def stop(self) -> None:
        for task in self._tasks:
            task.cancel()
        if self._tasks:
            await asyncio.gather(*self._tasks, return_exceptions=True)
        self._tasks.clear()

    async def publish(self, integration_event: IntegrationEvent) -> None:
        event_type = type(integration_event)
        topic_name = build_topic_name(event_type)
        self._total_published += 1

        subscriptions = self._registry.get_subscriptions_for(event_type, self._channel_capacity)
        if not subscriptions:
            return

        with trace_span(
            f"publish {topic_name}",
            kind=4,
            attributes={
                "messaging.system": "modular_monolith.channels",
                "messaging.destination.name": topic_name,
                "messaging.message.id": str(integration_event.id),
                "messaging.destination.subscription.count": len(subscriptions),
            },
        ):
            envelope = IntegrationEventEnvelope(
                event=integration_event,
                topic_name=topic_name,
                trace_parent=current_traceparent(),
                published_at_utc=utc_now(),
            )
            async def deliver(sub: SubscriptionChannel) -> None:
                if not outbox_delivery.get():
                    await sub.queue.put(envelope)
                    return
                ack = asyncio.get_running_loop().create_future()
                await sub.queue.put(replace(envelope, acknowledged=ack))
                await ack

            await asyncio.gather(*(deliver(sub) for sub in subscriptions))

    async def _consume_loop(self, channel: SubscriptionChannel) -> None:
        while True:
            envelope = await channel.queue.get()
            self._active_in_flight += 1
            try:
                await self._deliver_with_retry(channel, envelope)
            finally:
                self._active_in_flight -= 1
                channel.queue.task_done()

    async def _deliver_with_retry(self, channel: SubscriptionChannel, envelope: IntegrationEventEnvelope) -> None:
        for attempt in range(1, self._max_delivery_attempts + 1):
            try:
                with trace_span(
                    f"inbox.consume {channel.handler_type_name}",
                    kind=5,
                    parent_traceparent=envelope.trace_parent,
                    attributes={
                        "messaging.system": "modular_monolith.channels",
                        "messaging.destination.name": channel.topic_name,
                        "messaging.consumer.group.name": channel.subscription_name,
                        "messaging.message.id": str(envelope.event.id),
                        "messaging.delivery.attempt": attempt,
                    },
                ):
                    await channel.handler_fn(envelope.event)
                if envelope.acknowledged is not None and not envelope.acknowledged.done():
                    envelope.acknowledged.set_result(None)
                self._dead_letters.pop(uuid5(NAMESPACE_URL, f"{channel.subscription_name}:{envelope.event.id}"), None)
                channel.delivered_count += 1
                return
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                if attempt < self._max_delivery_attempts:
                    channel.retried_count += 1
                    backoff_ms = self._initial_retry_delay_ms * (1 << (attempt - 1))
                    logger.warning(
                        "Subscription %s failed event %s attempt %d/%d (%s); retrying in %dms.",
                        channel.subscription_name,
                        envelope.event.id,
                        attempt,
                        self._max_delivery_attempts,
                        exc,
                        backoff_ms,
                    )
                    await asyncio.sleep(backoff_ms / 1000.0)
                else:
                    if envelope.acknowledged is not None and not envelope.acknowledged.done():
                        envelope.acknowledged.set_exception(exc)
                    dl_id = uuid5(NAMESPACE_URL, f"{channel.subscription_name}:{envelope.event.id}")
                    if dl_id not in self._dead_letters:
                        channel.dead_lettered_count += 1
                    item = DeadLetterItem(
                        id=dl_id,
                        event_id=envelope.event.id,
                        topic_name=channel.topic_name,
                        subscription_name=channel.subscription_name,
                        error_message=str(exc),
                        attempts=attempt,
                        failed_at_utc=utc_now(),
                    )
                    self._dead_letters[dl_id] = _StoredDeadLetter(item=item, channel=channel, envelope=envelope)
                    logger.error(
                        "Subscription %s exhausted %d attempts for event %s; moved to dead-letter %s: %s",
                        channel.subscription_name,
                        attempt,
                        envelope.event.id,
                        dl_id,
                        exc,
                    )

    def get_snapshot(self) -> EventBusDiagnosticsSnapshot:
        channels = self._registry.ensure_frozen(self._channel_capacity)
        subs = sorted(
            (
                TopicSubscriptionTelemetry(
                    topic_name=c.topic_name,
                    event_type_name=c.event_type.__name__,
                    subscription_name=c.subscription_name,
                    handler_type_name=c.handler_type_name,
                    pending_messages=c.pending_count,
                    delivered_count=c.delivered_count,
                    retried_count=c.retried_count,
                    dead_lettered_count=c.dead_lettered_count,
                )
                for c in channels
            ),
            key=lambda s: (s.topic_name, s.subscription_name),
        )
        dls = sorted(
            (d.item for d in self._dead_letters.values()),
            key=lambda d: d.failed_at_utc,
            reverse=True,
        )
        return EventBusDiagnosticsSnapshot(
            total_published=self._total_published,
            total_delivered=sum(s.delivered_count for s in subs),
            total_retried=sum(s.retried_count for s in subs),
            total_dead_lettered=sum(s.dead_lettered_count for s in subs),
            active_in_flight=self._active_in_flight,
            subscriptions=subs,
            dead_letters=dls,
        )

    async def replay_dead_letter(self, dead_letter_id: UUID) -> bool:
        stored = self._dead_letters.pop(dead_letter_id, None)
        if stored is None:
            return False
        await stored.channel.queue.put(replace(stored.envelope, acknowledged=None))
        return True

    async def wait_for_idle(self, timeout_seconds: float = 10.0) -> bool:
        channels = self._registry.ensure_frozen(self._channel_capacity)
        loop = asyncio.get_running_loop()
        deadline = loop.time() + timeout_seconds
        while loop.time() < deadline:
            if self._active_in_flight == 0 and all(c.pending_count == 0 for c in channels):
                await asyncio.sleep(0.02)
                if self._active_in_flight == 0 and all(c.pending_count == 0 for c in channels):
                    return True
            await asyncio.sleep(0.015)
        return False
