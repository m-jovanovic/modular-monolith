export interface StockItemResponse {
  readonly id: string;
  readonly productId: string;
  readonly sku: string;
  readonly productName: string;
  readonly quantityOnHand: number;
  readonly quantityReserved: number;
  readonly availableQuantity: number;
  readonly reorderThreshold: number;
  readonly isLowStock: boolean;
  readonly isDiscontinued: boolean;
  readonly updatedAtUtc: string;
}
