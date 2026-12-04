from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID


@dataclass(frozen=True)
class DispatchShipmentCommand:
    shipment_id: UUID
    carrier: str
    tracking_code: str | None
