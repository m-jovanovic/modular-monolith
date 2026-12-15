import type { Money } from "../../../common/domain/index.js";
export interface ProductSnapshot {
  readonly productId: string;
  readonly sku: string;
  readonly name: string;
  readonly unitPrice: Money;
  readonly currency: string;
  readonly weightGrams: number;
}
