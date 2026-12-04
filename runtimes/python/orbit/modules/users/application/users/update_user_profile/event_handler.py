from __future__ import annotations

from orbit.common.application import EventBus
from orbit.modules.users.domain import UserProfileUpdatedDomainEvent
from orbit.modules.users.integration_events import UserProfileUpdatedIntegrationEvent


class UserProfileUpdatedDomainEventHandler:
    def __init__(self, event_bus: EventBus) -> None:
        self._event_bus = event_bus

    async def handle(self, domain_event: UserProfileUpdatedDomainEvent) -> None:
        await self._event_bus.publish(
            UserProfileUpdatedIntegrationEvent(
                id=domain_event.id,
                occurred_on_utc=domain_event.occurred_on_utc,
                user_id=domain_event.user_id,
                first_name=domain_event.first_name,
                last_name=domain_event.last_name,
            )
        )
