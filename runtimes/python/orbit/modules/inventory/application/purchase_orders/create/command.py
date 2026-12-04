from dataclasses import dataclass
from uuid import UUID


@dataclass(frozen=True)
class CreatePurchaseOrder:
    product_id: UUID
    supplier: str
    quantity: int
