from __future__ import annotations

from typing import Protocol


class PasswordHasher(Protocol):
    def hash_password(self, password: str, salt: bytes | None = None) -> str: ...
    def verify_password(self, password: str, password_hash: str) -> bool: ...
