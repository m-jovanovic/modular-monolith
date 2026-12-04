export interface StockMovementResponse {
  readonly id: string;
  readonly productId: string;
  readonly sku: string;
  readonly movementType: string;
  readonly quantityDelta: number;
  readonly reference: string;
  readonly occurredAtUtc: string;
}
