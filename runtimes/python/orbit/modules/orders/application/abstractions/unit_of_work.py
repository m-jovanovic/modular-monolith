from __future__ import annotations

from typing import Protocol


class OrdersUnitOfWork(Protocol):
    async def save_changes(self) -> int: ...
