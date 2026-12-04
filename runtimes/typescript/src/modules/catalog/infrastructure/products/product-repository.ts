import {
  type OutboxWakeupSignal,
  type SchemaTransactionContext,
  insertOutboxMessages,
} from "../../../../common/infrastructure/index.js";
import { Product, type ProductRepository, type ProductStatus } from "../../domain/index.js";

interface ProductDbRow {
  id: string;
  category_id: string;
  sku: string;
  name: string;
  description: string;
  unit_price: string | number;
  currency: string;
  weight_grams: number | string;
  initial_stock_quantity: number | string;
  reorder_threshold: number | string;
  status: ProductStatus;
  created_at_utc: Date | string;
  updated_at_utc: Date | string;
}

export class PgProductRepository implements ProductRepository {
  private readonly schemaName: string;
  private readonly tx: SchemaTransactionContext;
  private readonly wakeupSignal: OutboxWakeupSignal;

  public constructor(
    schemaName: string,
    tx: SchemaTransactionContext,
    wakeupSignal: OutboxWakeupSignal,
  ) {
    this.schemaName = schemaName;
    this.tx = tx;
    this.wakeupSignal = wakeupSignal;
  }

  public async getById(id: string): Promise<Product | null> {
    const res = await this.tx.client.query<ProductDbRow>(
      `SELECT id, category_id, sku, name, description, unit_price, currency, weight_grams,
              initial_stock_quantity, reorder_threshold, status, created_at_utc, updated_at_utc
       FROM catalog.products
       WHERE id = $1::uuid`,
      [id],
    );
    const row = res.rows[0];
    if (!row) {
      return null;
    }
    return Product.rehydrate({
      id: row.id,
      categoryId: row.category_id,
      sku: row.sku,
      name: row.name,
      description: row.description,
      unitPrice: Number(row.unit_price),
      currency: row.currency,
      weightGrams: Number(row.weight_grams),
      initialStockQuantity: Number(row.initial_stock_quantity),
      reorderThreshold: Number(row.reorder_threshold),
      status: row.status,
      createdAtUtc: new Date(row.created_at_utc),
      updatedAtUtc: new Date(row.updated_at_utc),
    });
  }

  public async existsBySku(sku: string): Promise<boolean> {
    const res = await this.tx.client.query(
      "SELECT 1 FROM catalog.products WHERE sku = $1 LIMIT 1",
      [sku],
    );
    return Boolean(res.rowCount && res.rowCount > 0);
  }

  public async insert(product: Product): Promise<void> {
    await this.tx.client.query(
      `INSERT INTO catalog.products (
         id, category_id, sku, name, description, unit_price, currency,
         weight_grams, initial_stock_quantity, reorder_threshold, status,
         created_at_utc, updated_at_utc
       ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13)`,
      [
        product.id,
        product.categoryId,
        product.sku,
        product.name,
        product.description,
        product.unitPrice,
        product.currency,
        product.weightGrams,
        product.initialStockQuantity,
        product.reorderThreshold,
        product.status,
        product.createdAtUtc,
        product.updatedAtUtc,
      ],
    );

    await insertOutboxMessages(this.tx, this.schemaName, [product], this.wakeupSignal);
  }

  public async update(product: Product): Promise<void> {
    await this.tx.client.query(
      `UPDATE catalog.products
       SET name = $2,
           description = $3,
           unit_price = $4,
           weight_grams = $5,
           status = $6,
           updated_at_utc = $7
       WHERE id = $1::uuid`,
      [
        product.id,
        product.name,
        product.description,
        product.unitPrice,
        product.weightGrams,
        product.status,
        product.updatedAtUtc,
      ],
    );

    await insertOutboxMessages(this.tx, this.schemaName, [product], this.wakeupSignal);
  }
}
