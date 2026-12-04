import {
  type OutboxWakeupSignal,
  type SchemaTransactionContext,
  insertOutboxMessages,
} from "../../../../common/infrastructure/index.js";
import {
  type ReservationStatus,
  StockItem,
  type StockMovement,
  type StockRepository,
  StockReservation,
  type StockReservationLine,
} from "../../domain/index.js";

interface StockItemDbRow {
  id: string;
  product_id: string;
  sku: string;
  product_name: string;
  quantity_on_hand: number | string;
  quantity_reserved: number | string;
  reorder_threshold: number | string;
  is_discontinued: boolean;
  updated_at_utc: Date | string;
  xmin?: string;
}

export class PgStockRepository implements StockRepository {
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

  public async lockOrder(orderId: string): Promise<void> {
    await this.tx.client.query("SELECT pg_advisory_xact_lock(hashtextextended($1::uuid::text, 0))", [orderId]);
  }

  public async isOrderCancelled(orderId: string): Promise<boolean> {
    const result = await this.tx.client.query("SELECT 1 FROM inventory.cancelled_orders WHERE order_id = $1", [orderId]);
    return result.rows.length > 0;
  }

  public async recordCancellation(orderId: string): Promise<void> {
    await this.tx.client.query("INSERT INTO inventory.cancelled_orders (order_id) VALUES ($1) ON CONFLICT DO NOTHING", [orderId]);
  }

  public async getByProductId(productId: string): Promise<StockItem | null> {
    const res = await this.tx.client.query<StockItemDbRow>(
      `SELECT id, product_id, sku, product_name, quantity_on_hand, quantity_reserved,
              reorder_threshold, is_discontinued, updated_at_utc, xmin::text AS xmin
       FROM inventory.stock_items
       WHERE product_id = $1::uuid`,
      [productId],
    );
    const row = res.rows[0];
    if (!row) {
      return null;
    }
    return this.mapStockItem(row);
  }

  public async getByProductIdsForUpdate(
    productIds: readonly string[],
  ): Promise<ReadonlyMap<string, StockItem>> {
    if (productIds.length === 0) {
      return new Map();
    }
    const orderedIds = Array.from(new Set(productIds.map((p) => p.toLowerCase()))).sort();
    const res = await this.tx.client.query<StockItemDbRow>(
      `SELECT id, product_id, sku, product_name, quantity_on_hand, quantity_reserved,
              reorder_threshold, is_discontinued, updated_at_utc, xmin::text AS xmin
       FROM inventory.stock_items
       WHERE product_id = ANY($1::uuid[])
       ORDER BY product_id
       FOR UPDATE`,
      [orderedIds],
    );

    const map = new Map<string, StockItem>();
    for (const row of res.rows) {
      map.set(row.product_id.toLowerCase(), this.mapStockItem(row));
    }
    return map;
  }

  public async getReservationByOrderId(orderId: string): Promise<StockReservation | null> {
    const headRes = await this.tx.client.query<{
      id: string;
      order_id: string;
      order_number: string;
      recipient_name: string;
      shipping_street: string;
      shipping_city: string;
      shipping_country: string;
      shipping_postal_code: string;
      status: ReservationStatus;
      rejection_reason: string | null;
      created_at_utc: Date | string;
      updated_at_utc: Date | string;
    }>(
      `SELECT id, order_id, order_number, recipient_name, shipping_street, shipping_city,
              shipping_country, shipping_postal_code, status, rejection_reason,
              created_at_utc, updated_at_utc
       FROM inventory.stock_reservations
       WHERE order_id = $1::uuid
       FOR UPDATE`,
      [orderId],
    );
    const head = headRes.rows[0];
    if (!head) {
      return null;
    }

    const lineRes = await this.tx.client.query<{
      id: string;
      stock_reservation_id: string;
      product_id: string;
      sku: string;
      product_name: string;
      quantity: number | string;
    }>(
      `SELECT id, stock_reservation_id, product_id, sku, product_name, quantity
       FROM inventory.stock_reservation_lines
       WHERE stock_reservation_id = $1::uuid`,
      [head.id],
    );

    const lines: StockReservationLine[] = lineRes.rows.map((l) => ({
      id: l.id,
      stockReservationId: l.stock_reservation_id,
      productId: l.product_id,
      sku: l.sku,
      productName: l.product_name,
      quantity: Number(l.quantity),
    }));

    return StockReservation.rehydrate({
      id: head.id,
      orderId: head.order_id,
      orderNumber: head.order_number,
      recipientName: head.recipient_name,
      shippingStreet: head.shipping_street,
      shippingCity: head.shipping_city,
      shippingCountry: head.shipping_country,
      shippingPostalCode: head.shipping_postal_code,
      status: head.status,
      rejectionReason: head.rejection_reason,
      createdAtUtc: new Date(head.created_at_utc),
      updatedAtUtc: new Date(head.updated_at_utc),
      lines,
    });
  }

  public async insertStockItem(item: StockItem): Promise<void> {
    await this.tx.client.query(
      `INSERT INTO inventory.stock_items (
         id, product_id, sku, product_name, quantity_on_hand, quantity_reserved,
         reorder_threshold, is_discontinued, updated_at_utc
       ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9)`,
      [
        item.id,
        item.productId,
        item.sku,
        item.productName,
        item.quantityOnHand,
        item.quantityReserved,
        item.reorderThreshold,
        item.isDiscontinued,
        item.updatedAtUtc,
      ],
    );
    await insertOutboxMessages(this.tx, this.schemaName, [item], this.wakeupSignal);
  }

  public async updateStockItem(item: StockItem): Promise<void> {
    await this.tx.client.query(
      `UPDATE inventory.stock_items
       SET quantity_on_hand = $2,
           quantity_reserved = $3,
           reorder_threshold = $4,
           is_discontinued = $5,
           updated_at_utc = $6
       WHERE id = $1::uuid`,
      [
        item.id,
        item.quantityOnHand,
        item.quantityReserved,
        item.reorderThreshold,
        item.isDiscontinued,
        item.updatedAtUtc,
      ],
    );
    await insertOutboxMessages(this.tx, this.schemaName, [item], this.wakeupSignal);
  }

  public async insertMovement(movement: StockMovement): Promise<void> {
    await this.tx.client.query(
      `INSERT INTO inventory.stock_movements (
         id, stock_item_id, product_id, sku, movement_type, quantity_delta, reference, occurred_at_utc
       ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8)`,
      [
        movement.id,
        movement.stockItemId,
        movement.productId,
        movement.sku,
        movement.movementType,
        movement.quantityDelta,
        movement.reference,
        movement.occurredAtUtc,
      ],
    );
  }

  public async insertReservation(reservation: StockReservation): Promise<void> {
    await this.tx.client.query(
      `INSERT INTO inventory.stock_reservations (
         id, order_id, order_number, recipient_name, shipping_street, shipping_city,
         shipping_country, shipping_postal_code, status, rejection_reason, created_at_utc, updated_at_utc
       ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12)`,
      [
        reservation.id,
        reservation.orderId,
        reservation.orderNumber,
        reservation.recipientName,
        reservation.shippingStreet,
        reservation.shippingCity,
        reservation.shippingCountry,
        reservation.shippingPostalCode,
        reservation.status,
        reservation.rejectionReason,
        reservation.createdAtUtc,
        reservation.updatedAtUtc,
      ],
    );

    for (const line of reservation.lines) {
      await this.tx.client.query(
        `INSERT INTO inventory.stock_reservation_lines (
           id, stock_reservation_id, product_id, sku, product_name, quantity
         ) VALUES ($1, $2, $3, $4, $5, $6)`,
        [
          line.id,
          line.stockReservationId,
          line.productId,
          line.sku,
          line.productName,
          line.quantity,
        ],
      );
    }

    await insertOutboxMessages(this.tx, this.schemaName, [reservation], this.wakeupSignal);
  }

  public async updateReservation(reservation: StockReservation): Promise<void> {
    await this.tx.client.query(
      `UPDATE inventory.stock_reservations
       SET status = $2,
           rejection_reason = $3,
           updated_at_utc = $4
       WHERE id = $1::uuid`,
      [reservation.id, reservation.status, reservation.rejectionReason, reservation.updatedAtUtc],
    );
    await insertOutboxMessages(this.tx, this.schemaName, [reservation], this.wakeupSignal);
  }

  private mapStockItem(row: StockItemDbRow): StockItem {
    return StockItem.rehydrate({
      id: row.id,
      productId: row.product_id,
      sku: row.sku,
      productName: row.product_name,
      quantityOnHand: Number(row.quantity_on_hand),
      quantityReserved: Number(row.quantity_reserved),
      reorderThreshold: Number(row.reorder_threshold),
      isDiscontinued: Boolean(row.is_discontinued),
      updatedAtUtc: new Date(row.updated_at_utc),
      rowXmin: row.xmin ?? null,
    });
  }
}
