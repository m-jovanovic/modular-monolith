import type { PurchaseOrder } from "../../../domain/index.js";

export type PurchaseOrderResponse = PurchaseOrder & {
  readonly sku: string;
  readonly productName: string;
};
