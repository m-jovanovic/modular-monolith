export interface AdjustStockCommand {
  readonly productId: string;
  readonly quantityDelta: number;
  readonly reorderThreshold?: number | null;
  readonly reason: string;
}
