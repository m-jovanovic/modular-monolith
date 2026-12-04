export interface CreatePurchaseOrderCommand {
  readonly productId: string;
  readonly supplier: string;
  readonly quantity: number;
}
