from __future__ import annotations

import asyncio
from dataclasses import dataclass
from uuid import UUID

from modular_monolith.common.domain import Result
from modular_monolith.common.event_bus.dispatcher import DeadLetterItem, SubscriptionDispatcher
from modular_monolith.common.event_bus.events import EventBus
from modular_monolith.common.event_bus.subscriptions import Subscriptions


@dataclass(frozen=True)
class SubscriptionTelemetry:
    topic_name: str
    event_type_name: str
    subscription_name: str
    handler_type_name: str
    pending_messages: int
    delivered_count: int
    retried_count: int
    dead_lettered_count: int
    # The depth of the broker dead-letter queue; zero in memory.
    dead_letter_queue_messages: int


@dataclass(frozen=True)
class EventBusSnapshot:
    """The anonymous-safe view: counters and subscriptions, no error text."""

    transport: str
    total_published: int
    total_delivered: int
    total_retried: int
    total_dead_lettered: int
    active_in_flight: int
    subscriptions: list[SubscriptionTelemetry]


class EventBusDiagnostics:
    """Reads the dispatcher and the selected transport for the system endpoints and tests."""

    def __init__(self, bus: EventBus, subscriptions: Subscriptions, dispatcher: SubscriptionDispatcher) -> None:
        self._bus = bus
        self._subscriptions = subscriptions
        self._dispatcher = dispatcher

    @property
    def transport_name(self) -> str:
        return self._bus.transport_name

    async def snapshot(self) -> EventBusSnapshot:
        rows = [
            SubscriptionTelemetry(
                topic_name=s.topic_name,
                event_type_name=s.event_type.__name__,
                subscription_name=s.name,
                handler_type_name=s.handler_type_name,
                pending_messages=await self._bus.pending_count(s.name),
                delivered_count=s.delivered,
                retried_count=s.retried,
                dead_lettered_count=s.dead_lettered,
                dead_letter_queue_messages=await self._bus.dead_letter_count(s.name),
            )
            for s in self._subscriptions.all()
        ]
        return EventBusSnapshot(
            transport=self._bus.transport_name,
            total_published=self._dispatcher.published,
            total_delivered=sum(r.delivered_count for r in rows),
            total_retried=sum(r.retried_count for r in rows),
            total_dead_lettered=sum(r.dead_lettered_count for r in rows),
            active_in_flight=self._dispatcher.in_flight,
            subscriptions=rows,
        )

    def dead_letters(self) -> list[DeadLetterItem]:
        """Dead-lettered deliveries, newest first."""
        return sorted(self._dispatcher.dead_letters(), key=lambda d: d.failed_at_utc, reverse=True)

    async def replay_dead_letter(self, dead_letter_id: UUID) -> Result[None]:
        """Runs the dead-lettered delivery's handler again in this process. Fails with NOT_FOUND for an unknown
        id, and with CONFLICT and the handler's error when it used up its attempts again."""
        return await self._dispatcher.replay(dead_letter_id, self._bus.transport_name)

    async def redrive(self, subscription_name: str) -> int | None:
        """Moves a subscription's broker dead letters back to its queue and returns how many it moved, or None
        for an unknown name. Raises when the broker is unreachable or fails midway."""
        if not any(s.name == subscription_name for s in self._subscriptions.all()):
            return None
        return await self._bus.redrive(subscription_name)

    async def wait_for_idle(self, timeout_seconds: float = 10.0) -> bool:
        loop = asyncio.get_running_loop()
        deadline = loop.time() + max(0.01, timeout_seconds)
        while loop.time() < deadline:
            if await self._is_idle():
                await asyncio.sleep(0.02)
                if await self._is_idle():
                    return True
            await asyncio.sleep(0.015)
        return False

    async def _is_idle(self) -> bool:
        if self._dispatcher.in_flight > 0:
            return False
        for sub in self._subscriptions.all():
            if await self._bus.pending_count(sub.name) > 0:
                return False
        return True
