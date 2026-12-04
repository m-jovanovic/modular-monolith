from dataclasses import dataclass
from uuid import UUID


@dataclass(frozen=True)
class ReceivePurchaseOrder:
    order_id: UUID
    quantity: int
    receipt_reference: str
