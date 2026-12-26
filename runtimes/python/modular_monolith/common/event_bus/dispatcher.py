from __future__ import annotations

import asyncio
import logging
from dataclasses import dataclass
from datetime import datetime
from uuid import UUID

from modular_monolith.common.domain import Error, Result, new_uuid, utc_now
from modular_monolith.common.event_bus.events import IntegrationEvent
from modular_monolith.common.event_bus.subscriptions import Subscription
from modular_monolith.common.metrics import (
    EVENT_BUS_DEAD_LETTERED,
    EVENT_BUS_DELIVERED,
    EVENT_BUS_PUBLISHED,
    EVENT_BUS_RETRIED,
    metrics,
)
from modular_monolith.common.telemetry import trace_span

logger = logging.getLogger("modular_monolith.event_bus")

IN_MEMORY_TRANSPORT = "in-memory"

# How many deliveries per consumer must be dead-lettered in a row before a subscription counts as failing. Under
# load that takes about 4.5 seconds with the default retries, so a short outage is still waited out.
_FAIL_FAST_AFTER = 20


def publish_span(transport: str, topic: str, event: IntegrationEvent):
    return trace_span(
        f"publish {topic}",
        kind=4,
        attributes={
            "messaging.system": transport,
            "messaging.destination.name": topic,
            "messaging.message.id": str(event.id),
        },
    )

def _count(name: str, subscription: Subscription) -> None:
    metrics.add(name, 1, {"topic": subscription.topic_name, "subscription": subscription.name})


@dataclass(frozen=True)
class EventBusOptions:
    channel_capacity: int = 1024
    max_delivery_attempts: int = 3
    initial_retry_delay_ms: int = 75
    # Deliveries of one subscription handled at the same time (the RabbitMQ prefetch count).
    consumer_concurrency: int = 4


@dataclass(frozen=True)
class DeadLetterItem:
    id: UUID
    event_id: UUID
    topic_name: str
    subscription_name: str
    error_message: str
    attempts: int
    failed_at_utc: datetime


@dataclass(frozen=True)
class _StoredDeadLetter:
    item: DeadLetterItem
    subscription: Subscription
    event: IntegrationEvent


class SubscriptionDispatcher:
    """Runs one subscription's handler for one event, for every transport: retries with exponential
    backoff, consumer spans, delivery counters and the dead-letter list."""

    def __init__(self, options: EventBusOptions) -> None:
        self.options = EventBusOptions(
            channel_capacity=max(16, options.channel_capacity),
            max_delivery_attempts=max(1, options.max_delivery_attempts),
            initial_retry_delay_ms=max(0, options.initial_retry_delay_ms),
            consumer_concurrency=max(1, options.consumer_concurrency),
        )
        self.in_flight = 0
        self.published = 0
        self._dead_letters: dict[str, _StoredDeadLetter] = {}

    async def deliver(
        self,
        subscription: Subscription,
        event: IntegrationEvent,
        trace_parent: str | None,
        transport_name: str,
    ) -> bool:
        """Returns True once the handler succeeds, or False after the last attempt is dead-lettered."""
        self.in_flight += 1
        try:
            return await self._deliver_with_retry(subscription, event, trace_parent, transport_name)
        finally:
            self.in_flight -= 1

    def record_published(self, topic_name: str) -> None:
        """Counts a publish for the architecture endpoint and the eventbus.published metric."""
        self.published += 1
        metrics.add(EVENT_BUS_PUBLISHED, 1, {"topic": topic_name})

    def dead_letters(self) -> list[DeadLetterItem]:
        return [d.item for d in self._dead_letters.values()]

    async def replay(self, dead_letter_id: UUID, transport_name: str) -> Result[None]:
        found = next(((key, d) for key, d in self._dead_letters.items() if d.item.id == dead_letter_id), None)
        if found is None:
            return Result.failure(Error.not_found("General.NotFound", "There is no dead letter with this id."))
        key, stored = found
        if await self.deliver(stored.subscription, stored.event, None, transport_name):
            return Result.success(None)
        # The failed replay replaced the stored item, so it carries the latest error.
        error = self._dead_letters[key].item.error_message
        return Result.failure(Error.conflict("EventBus.ReplayFailed", f"The handler failed again: {error}"))

    def _attempts_for(self, subscription: Subscription, transport_name: str) -> int:
        """How often a delivery is tried. The in-memory bus keeps the publisher, and so the event's other
        subscribers, waiting while a delivery is retried. A subscription that fails every event therefore gets
        one attempt per delivery until one succeeds; the outbox delivers the event again later. With RabbitMQ
        nobody waits for the handler, so it always gets every attempt."""
        failing = subscription.failed_in_a_row >= _FAIL_FAST_AFTER * self.options.consumer_concurrency
        return 1 if failing and transport_name == IN_MEMORY_TRANSPORT else self.options.max_delivery_attempts

    async def _deliver_with_retry(
        self,
        subscription: Subscription,
        event: IntegrationEvent,
        trace_parent: str | None,
        transport_name: str,
    ) -> bool:
        key = f"{subscription.name}:{event.id}"
        attempts = self._attempts_for(subscription, transport_name)
        for attempt in range(1, attempts + 1):
            try:
                with trace_span(
                    f"process {subscription.name}",
                    kind=5,
                    parent_traceparent=trace_parent,
                    attributes={
                        "messaging.system": transport_name,
                        "messaging.destination.name": subscription.topic_name,
                        "messaging.consumer.group.name": subscription.name,
                        "messaging.message.id": str(event.id),
                        "messaging.delivery.attempt": attempt,
                    },
                ):
                    await subscription.handler(event)
                self._dead_letters.pop(key, None)
                subscription.failed_in_a_row = 0
                subscription.delivered += 1
                _count(EVENT_BUS_DELIVERED, subscription)
                return True
            except Exception as exc:
                if attempt >= attempts:
                    logger.error(
                        "Subscription %s exhausted %d attempts for event %s; dead-lettered: %s",
                        subscription.name,
                        attempt,
                        event.id,
                        exc,
                    )
                    # A redelivery that fails again keeps the existing id, so it stays stable for replay.
                    existing = self._dead_letters.get(key)
                    self._dead_letters[key] = _StoredDeadLetter(
                        item=DeadLetterItem(
                            id=existing.item.id if existing else new_uuid(),
                            event_id=event.id,
                            topic_name=subscription.topic_name,
                            subscription_name=subscription.name,
                            error_message=str(exc),
                            attempts=attempt,
                            failed_at_utc=utc_now(),
                        ),
                        subscription=subscription,
                        event=event,
                    )
                    subscription.failed_in_a_row += 1
                    subscription.dead_lettered += 1
                    _count(EVENT_BUS_DEAD_LETTERED, subscription)
                    return False
                backoff_ms = self.options.initial_retry_delay_ms * (1 << (attempt - 1))
                logger.warning(
                    "Subscription %s failed event %s on attempt %d/%d; retrying in %dms: %s",
                    subscription.name,
                    event.id,
                    attempt,
                    attempts,
                    backoff_ms,
                    exc,
                )
                subscription.retried += 1
                _count(EVENT_BUS_RETRIED, subscription)
                await asyncio.sleep(backoff_ms / 1000.0)
        return False
