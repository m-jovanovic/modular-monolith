from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime
from uuid import UUID


@dataclass(frozen=True)
class UserResponse:
    id: UUID
    email: str
    first_name: str
    last_name: str
    is_active: bool
    created_at_utc: datetime
    roles: list[str]
