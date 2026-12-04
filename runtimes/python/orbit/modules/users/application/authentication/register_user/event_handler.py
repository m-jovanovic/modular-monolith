from __future__ import annotations

from orbit.common.application import EventBus, OrbitException
from orbit.modules.users.application.users.get_user.handler import GetUserQueryHandler
from orbit.modules.users.domain import UserRegisteredDomainEvent
from orbit.modules.users.integration_events import UserRegisteredIntegrationEvent


class UserRegisteredDomainEventHandler:
    def __init__(self, get_user: GetUserQueryHandler, event_bus: EventBus) -> None:
        self._get_user = get_user
        self._event_bus = event_bus

    async def handle(self, domain_event: UserRegisteredDomainEvent) -> None:
        res = await self._get_user.handle(domain_event.user_id)
        if res.is_failure:
            raise OrbitException("GetUserQuery", res.error)
        u = res.value
        await self._event_bus.publish(
            UserRegisteredIntegrationEvent(
                id=domain_event.id,
                occurred_on_utc=domain_event.occurred_on_utc,
                user_id=u.id,
                email=u.email,
                first_name=u.first_name,
                last_name=u.last_name,
            )
        )
