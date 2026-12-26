from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime
from uuid import UUID


@dataclass(frozen=True)
class Customer:
    id: UUID
    email: str
    first_name: str
    last_name: str
    created_at_utc: datetime

    @property
    def full_name(self) -> str:
        return f"{self.first_name} {self.last_name}".strip()

    @staticmethod
    def create(
        customer_id: UUID,
        email: str,
        first_name: str,
        last_name: str,
        created_at_utc: datetime,
    ) -> Customer:
        return Customer(
            id=customer_id,
            email=email.strip().lower(),
            first_name=first_name.strip(),
            last_name=last_name.strip(),
            created_at_utc=created_at_utc,
        )
