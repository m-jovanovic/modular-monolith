import type { PgPoolClient } from "../../../../common/infrastructure/index.js";
import type { PurchaseOrder, PurchaseOrderRepository } from "../../domain/index.js";

export class PgPurchaseOrderRepository implements PurchaseOrderRepository {
  public constructor(private readonly client: PgPoolClient) {}

  public async insert(order: PurchaseOrder): Promise<void> {
    await this.client.query(
      `INSERT INTO inventory.purchase_orders
         (id, product_id, supplier, ordered_quantity, received_quantity, status, created_at_utc, updated_at_utc)
       VALUES ($1, $2, $3, $4, $5, $6, $7, $8)`,
      [order.id, order.productId, order.supplier, order.orderedQuantity, order.receivedQuantity,
       order.status, order.createdAtUtc, order.updatedAtUtc],
    );
  }

  public async getForUpdate(id: string): Promise<PurchaseOrder | null> {
    const result = await this.client.query<PurchaseOrder>(
      `SELECT id, product_id AS "productId", supplier, ordered_quantity AS "orderedQuantity",
              received_quantity AS "receivedQuantity", status, created_at_utc AS "createdAtUtc",
              updated_at_utc AS "updatedAtUtc"
       FROM inventory.purchase_orders WHERE id = $1 FOR UPDATE`,
      [id],
    );
    return result.rows[0] ?? null;
  }

  public async update(order: PurchaseOrder): Promise<void> {
    await this.client.query(
      `UPDATE inventory.purchase_orders SET received_quantity = $2, status = $3, updated_at_utc = $4
       WHERE id = $1`,
      [order.id, order.receivedQuantity, order.status, order.updatedAtUtc],
    );
  }

  public async getReceiptQuantity(id: string, reference: string): Promise<number | null> {
    const result = await this.client.query<{ quantity: number }>(
      `SELECT quantity FROM inventory.purchase_order_receipts
       WHERE purchase_order_id = $1 AND receipt_reference = $2`,
      [id, reference],
    );
    return result.rows[0]?.quantity ?? null;
  }

  public async insertReceipt(id: string, reference: string, quantity: number): Promise<void> {
    await this.client.query(
      `INSERT INTO inventory.purchase_order_receipts (purchase_order_id, receipt_reference, quantity)
       VALUES ($1, $2, $3)`,
      [id, reference, quantity],
    );
  }
}
