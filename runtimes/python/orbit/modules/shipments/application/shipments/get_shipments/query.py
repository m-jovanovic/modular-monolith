from __future__ import annotations

from dataclasses import dataclass


@dataclass(frozen=True)
class GetShipmentsQuery:
    status: str | None = None
