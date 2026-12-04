import type { StockItemResponse } from "../stock/get-stock-items/response.js";

export interface StockSqlRow extends Record<string, unknown> {
  id: string;
  product_id: string;
  sku: string;
  product_name: string;
  quantity_on_hand: number | string;
  quantity_reserved: number | string;
  available_quantity: number | string;
  reorder_threshold: number | string;
  is_low_stock: boolean;
  is_discontinued: boolean;
  updated_at_utc: Date | string;
}

export function mapStockRow(r: StockSqlRow): StockItemResponse {
  return {
    id: r.id,
    productId: r.product_id,
    sku: r.sku,
    productName: r.product_name,
    quantityOnHand: Number(r.quantity_on_hand),
    quantityReserved: Number(r.quantity_reserved),
    availableQuantity: Number(r.available_quantity),
    reorderThreshold: Number(r.reorder_threshold),
    isLowStock: Boolean(r.is_low_stock),
    isDiscontinued: Boolean(r.is_discontinued),
    updatedAtUtc: new Date(r.updated_at_utc).toISOString(),
  };
}
