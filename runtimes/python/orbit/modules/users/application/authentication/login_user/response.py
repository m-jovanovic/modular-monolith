from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID


@dataclass(frozen=True)
class AuthTokenResponse:
    access_token: str
    user_id: UUID
    email: str
    first_name: str
    last_name: str
    roles: list[str]
    permissions: list[str]
