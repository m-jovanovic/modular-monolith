import type { PurchaseOrder } from "./purchase-order.js";

export interface PurchaseOrderRepository {
  insert(order: PurchaseOrder): Promise<void>;
  getForUpdate(id: string): Promise<PurchaseOrder | null>;
  update(order: PurchaseOrder): Promise<void>;
  getReceiptQuantity(id: string, reference: string): Promise<number | null>;
  insertReceipt(id: string, reference: string, quantity: number): Promise<void>;
}
