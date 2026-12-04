from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID


@dataclass(frozen=True)
class StartShipmentPickingCommand:
    shipment_id: UUID
