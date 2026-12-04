from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID

from orbit.common.domain import DomainEvent


@dataclass(frozen=True)
class OrderCancelledDomainEvent(DomainEvent):
    order_id: UUID
    order_number: str
    reason: str
