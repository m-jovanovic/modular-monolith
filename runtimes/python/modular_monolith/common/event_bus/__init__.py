from __future__ import annotations

from dataclasses import dataclass, field

from modular_monolith.common.event_bus.diagnostics import EventBusDiagnostics
from modular_monolith.common.event_bus.dispatcher import EventBusOptions, SubscriptionDispatcher
from modular_monolith.common.event_bus.events import EventBus, IntegrationEvent, build_topic_name
from modular_monolith.common.event_bus.in_memory import InMemoryEventBus
from modular_monolith.common.event_bus.rabbitmq import RabbitMqEventBus, RabbitMqOptions
from modular_monolith.common.event_bus.subscriptions import Subscriptions


@dataclass(frozen=True)
class EventBusConfig:
    transport: str = "InMemory"
    options: EventBusOptions = field(default_factory=EventBusOptions)
    rabbitmq: RabbitMqOptions = field(default_factory=RabbitMqOptions)


@dataclass(frozen=True)
class EventBusRuntime:
    bus: EventBus
    subscriptions: Subscriptions
    diagnostics: EventBusDiagnostics


def create_event_bus(config: EventBusConfig) -> EventBusRuntime:
    """Builds the transport selected by EventBus__Transport, sharing one dispatcher."""
    subscriptions = Subscriptions()
    dispatcher = SubscriptionDispatcher(config.options)
    bus: EventBus
    if config.transport.lower() == "rabbitmq":
        bus = RabbitMqEventBus(config.rabbitmq, subscriptions, dispatcher)
    else:
        bus = InMemoryEventBus(subscriptions, dispatcher)
    return EventBusRuntime(
        bus=bus, subscriptions=subscriptions, diagnostics=EventBusDiagnostics(bus, subscriptions, dispatcher)
    )


__all__ = [
    "EventBus",
    "EventBusConfig",
    "EventBusDiagnostics",
    "EventBusOptions",
    "IntegrationEvent",
    "RabbitMqEventBus",
    "RabbitMqOptions",
    "Subscriptions",
    "build_topic_name",
    "create_event_bus",
]
