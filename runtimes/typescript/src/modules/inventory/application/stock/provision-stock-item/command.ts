export interface ProvisionStockItemCommand {
  readonly productId: string;
  readonly sku: string;
  readonly productName: string;
  readonly initialQuantity: number;
  readonly reorderThreshold: number;
}
