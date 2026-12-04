from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID


@dataclass(frozen=True)
class UpdateUserProfileCommand:
    user_id: UUID
    first_name: str
    last_name: str
