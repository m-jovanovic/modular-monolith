from dataclasses import dataclass
from datetime import datetime
from uuid import UUID


@dataclass(frozen=True)
class PurchaseOrderResponse:
    id: UUID
    productId: UUID
    sku: str
    productName: str
    supplier: str
    orderedQuantity: int
    receivedQuantity: int
    status: str
    createdAtUtc: datetime
    updatedAtUtc: datetime
