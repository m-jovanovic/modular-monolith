from __future__ import annotations

from collections.abc import Sequence
from typing import Protocol
from uuid import UUID


class JwtProvider(Protocol):
    def create_token(self, user_id: UUID, identity_id: str, email: str, roles: Sequence[str]) -> str: ...
