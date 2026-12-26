import type { MoneyValue } from "../../../common/domain/index.js";
export interface OrderLineItemContract {
  readonly productId: string;
  readonly sku: string;
  readonly productName: string;
  readonly quantity: number;
  readonly unitPrice: MoneyValue;
}
