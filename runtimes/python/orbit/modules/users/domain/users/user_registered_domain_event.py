from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID

from orbit.common.domain import DomainEvent


@dataclass(frozen=True)
class UserRegisteredDomainEvent(DomainEvent):
    user_id: UUID
