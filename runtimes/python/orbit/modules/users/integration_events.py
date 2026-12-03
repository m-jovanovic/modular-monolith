from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID

from orbit.common.application import IntegrationEvent


@dataclass(frozen=True)
class UserRegisteredIntegrationEvent(IntegrationEvent):
    user_id: UUID
    email: str
    first_name: str
    last_name: str


@dataclass(frozen=True)
class UserProfileUpdatedIntegrationEvent(IntegrationEvent):
    user_id: UUID
    first_name: str
    last_name: str
