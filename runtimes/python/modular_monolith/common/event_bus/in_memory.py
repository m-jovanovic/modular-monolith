from __future__ import annotations

import asyncio
from dataclasses import dataclass

from modular_monolith.common.event_bus.dispatcher import IN_MEMORY_TRANSPORT, SubscriptionDispatcher
from modular_monolith.common.event_bus.events import IntegrationEvent, build_topic_name
from modular_monolith.common.event_bus.subscriptions import Subscription, Subscriptions
from modular_monolith.common.telemetry import trace_span


@dataclass(frozen=True)
class _Envelope:
    event: IntegrationEvent
    trace_parent: str | None
    receipt: asyncio.Future[bool]


class InMemoryEventBus:
    """Routes each event in O(1) to one bounded asyncio.Queue per subscription, read by `consumer_concurrency`
    consumers. Publish returns only after every subscriber handled the event, and raises if any dead-lettered
    it, so the outbox keeps the row and retries it later."""

    transport_name = IN_MEMORY_TRANSPORT

    def __init__(self, subscriptions: Subscriptions, dispatcher: SubscriptionDispatcher) -> None:
        self._subscriptions = subscriptions
        self._dispatcher = dispatcher
        self._queues: dict[str, asyncio.Queue[_Envelope]] | None = None
        self._tasks: list[asyncio.Task[None]] = []
        self._blocked_puts: set[asyncio.Task[None]] = set()

    async def start(self) -> None:
        if self._queues is not None:
            return
        self._queues = {}
        for sub in self._subscriptions.all():
            queue: asyncio.Queue[_Envelope] = asyncio.Queue(maxsize=self._dispatcher.options.channel_capacity)
            self._queues[sub.name] = queue
            for index in range(self._dispatcher.options.consumer_concurrency):
                self._tasks.append(
                    asyncio.create_task(self._consume(sub, queue), name=f"event-bus-{sub.name}-{index}")
                )

    async def stop(self) -> None:
        queues, self._queues = self._queues, None
        tasks, self._tasks = self._tasks, []
        tasks.extend(self._blocked_puts)
        for task in tasks:
            task.cancel()
        for queue in (queues or {}).values():
            while not queue.empty():
                queue.get_nowait().receipt.cancel()
                queue.task_done()
        await asyncio.gather(*tasks, return_exceptions=True)

    async def publish(self, integration_event: IntegrationEvent) -> None:
        queues = self._queues
        if queues is None:
            raise RuntimeError("The event bus has not started.")
        topic_name = build_topic_name(type(integration_event))
        self._dispatcher.record_published(topic_name)
        subscriptions = self._subscriptions.for_topic(topic_name)
        if not subscriptions:
            return

        with trace_span(
            f"publish {topic_name}",
            kind=4,
            attributes={
                "messaging.system": self.transport_name,
                "messaging.destination.name": topic_name,
                "messaging.message.id": str(integration_event.id),
            },
        ) as span:
            loop = asyncio.get_running_loop()
            receipts: list[asyncio.Future[bool]] = []
            for sub in subscriptions:
                receipt: asyncio.Future[bool] = loop.create_future()
                queue = queues[sub.name]
                envelope = _Envelope(integration_event, span.to_traceparent(), receipt)
                if queue.full():
                    # Track blocked puts so stopping can release producers even on Python 3.11/3.12.
                    put = asyncio.create_task(queue.put(envelope))
                    self._blocked_puts.add(put)
                    try:
                        await put
                    finally:
                        self._blocked_puts.discard(put)
                    if self._queues is not queues:
                        raise asyncio.CancelledError
                else:
                    queue.put_nowait(envelope)
                receipts.append(receipt)
            results = await asyncio.gather(*receipts)
        failed = sum(1 for delivered in results if not delivered)
        if failed:
            raise RuntimeError(f"{failed} subscriber(s) of {topic_name} dead-lettered event {integration_event.id}.")

    async def pending_count(self, subscription_name: str) -> int:
        queue = (self._queues or {}).get(subscription_name)
        return queue.qsize() if queue is not None else 0

    async def dead_letter_count(self, subscription_name: str) -> int:
        """Zero: a failed event stays in the publisher's outbox."""
        return 0

    async def redrive(self, subscription_name: str) -> int:
        """Nothing to move, see `dead_letter_count`."""
        return 0

    async def _consume(self, sub: Subscription, queue: asyncio.Queue[_Envelope]) -> None:
        while True:
            envelope = await queue.get()
            try:
                delivered = await self._dispatcher.deliver(
                    sub, envelope.event, envelope.trace_parent, self.transport_name
                )
                if not envelope.receipt.done():
                    envelope.receipt.set_result(delivered)
            finally:
                if not envelope.receipt.done():
                    envelope.receipt.cancel()
                queue.task_done()
