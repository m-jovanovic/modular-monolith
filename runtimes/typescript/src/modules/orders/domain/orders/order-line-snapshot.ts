import type { Money } from "../../../../common/domain/index.js";
export interface OrderLineSnapshot {
  readonly productId: string;
  readonly sku: string;
  readonly productName: string;
  readonly quantity: number;
  readonly unitPrice: Money;
}
