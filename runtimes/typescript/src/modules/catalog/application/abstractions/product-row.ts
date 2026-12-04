import type { ProductResponse } from "../products/get-product-by-id/response.js";

export interface ProductSqlRow extends Record<string, unknown> {
  id: string;
  category_id: string;
  category_name: string;
  sku: string;
  name: string;
  description: string;
  unit_price: string | number;
  currency: string;
  weight_grams: number | string;
  initial_stock_quantity: number | string;
  reorder_threshold: number | string;
  status: string;
  created_at_utc: Date | string;
  updated_at_utc: Date | string;
}

export function mapProductRow(row: ProductSqlRow): ProductResponse {
  return {
    id: row.id,
    categoryId: row.category_id,
    categoryName: row.category_name,
    sku: row.sku,
    name: row.name,
    description: row.description,
    unitPrice: Number(row.unit_price),
    currency: row.currency,
    weightGrams: Number(row.weight_grams),
    initialStockQuantity: Number(row.initial_stock_quantity),
    reorderThreshold: Number(row.reorder_threshold),
    status: row.status,
    createdAtUtc: new Date(row.created_at_utc).toISOString(),
    updatedAtUtc: new Date(row.updated_at_utc).toISOString(),
  };
}
