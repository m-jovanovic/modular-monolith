from __future__ import annotations

from typing import Protocol


class ShipmentsUnitOfWork(Protocol):
    async def save_changes(self) -> int: ...
