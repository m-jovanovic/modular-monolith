import {
  type OutboxWakeupSignal,
  type SchemaTransactionContext,
  insertOutboxMessages,
} from "../../../../common/infrastructure/index.js";
import { Order, type OrderItem, type OrderRepository, type OrderStatus } from "../../domain/index.js";

export class PgOrderRepository implements OrderRepository {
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

  public async getById(id: string): Promise<Order | null> {
    const headRes = await this.tx.client.query<{
      id: string;
      order_number: string;
      customer_id: string;
      customer_name: string;
      customer_email: string;
      shipping_street: string;
      shipping_city: string;
      shipping_country: string;
      shipping_postal_code: string;
      currency: string;
      total_amount: string | number;
      status: OrderStatus;
      carrier: string | null;
      tracking_code: string | null;
      rejection_reason: string | null;
      cancellation_reason: string | null;
      created_at_utc: Date | string;
      updated_at_utc: Date | string;
    }>(
      `SELECT id, order_number, customer_id, customer_name, customer_email,
              shipping_street, shipping_city, shipping_country, shipping_postal_code,
              currency, total_amount, status, carrier, tracking_code,
              rejection_reason, cancellation_reason, created_at_utc, updated_at_utc
       FROM orders.orders
       WHERE id = $1::uuid
       FOR UPDATE`,
      [id],
    );
    const head = headRes.rows[0];
    if (!head) {
      return null;
    }

    const itemRes = await this.tx.client.query<{
      id: string;
      order_id: string;
      product_id: string;
      sku: string;
      product_name: string;
      quantity: number | string;
      unit_price: string | number;
      line_total: string | number;
    }>(
      `SELECT id, order_id, product_id, sku, product_name, quantity, unit_price, line_total
       FROM orders.order_items
       WHERE order_id = $1::uuid
       ORDER BY sku ASC`,
      [id],
    );

    const items: OrderItem[] = itemRes.rows.map((r) => ({
      id: r.id,
      orderId: r.order_id,
      productId: r.product_id,
      sku: r.sku,
      productName: r.product_name,
      quantity: Number(r.quantity),
      unitPrice: Number(r.unit_price),
      lineTotal: Number(r.line_total),
    }));

    return Order.rehydrate({
      id: head.id,
      orderNumber: head.order_number,
      customerId: head.customer_id,
      customerName: head.customer_name,
      customerEmail: head.customer_email,
      shippingStreet: head.shipping_street,
      shippingCity: head.shipping_city,
      shippingCountry: head.shipping_country,
      shippingPostalCode: head.shipping_postal_code,
      currency: head.currency,
      totalAmount: Number(head.total_amount),
      status: head.status,
      carrier: head.carrier,
      trackingCode: head.tracking_code,
      rejectionReason: head.rejection_reason,
      cancellationReason: head.cancellation_reason,
      createdAtUtc: new Date(head.created_at_utc),
      updatedAtUtc: new Date(head.updated_at_utc),
      items,
    });
  }

  public async insert(order: Order): Promise<void> {
    await this.tx.client.query(
      `INSERT INTO orders.orders (
         id, order_number, customer_id, customer_name, customer_email,
         shipping_street, shipping_city, shipping_country, shipping_postal_code,
         currency, total_amount, status, carrier, tracking_code,
         rejection_reason, cancellation_reason, created_at_utc, updated_at_utc
       ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14, $15, $16, $17, $18)`,
      [
        order.id,
        order.orderNumber,
        order.customerId,
        order.customerName,
        order.customerEmail,
        order.shippingStreet,
        order.shippingCity,
        order.shippingCountry,
        order.shippingPostalCode,
        order.currency,
        order.totalAmount,
        order.status,
        order.carrier,
        order.trackingCode,
        order.rejectionReason,
        order.cancellationReason,
        order.createdAtUtc,
        order.updatedAtUtc,
      ],
    );

    for (const item of order.items) {
      await this.tx.client.query(
        `INSERT INTO orders.order_items (
           id, order_id, product_id, sku, product_name, quantity, unit_price, line_total
         ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8)`,
        [
          item.id,
          item.orderId,
          item.productId,
          item.sku,
          item.productName,
          item.quantity,
          item.unitPrice,
          item.lineTotal,
        ],
      );
    }

    await insertOutboxMessages(this.tx, this.schemaName, [order], this.wakeupSignal);
  }

  public async update(order: Order): Promise<void> {
    await this.tx.client.query(
      `UPDATE orders.orders
       SET status = $2,
           carrier = $3,
           tracking_code = $4,
           rejection_reason = $5,
           cancellation_reason = $6,
           updated_at_utc = $7
       WHERE id = $1::uuid`,
      [
        order.id,
        order.status,
        order.carrier,
        order.trackingCode,
        order.rejectionReason,
        order.cancellationReason,
        order.updatedAtUtc,
      ],
    );

    await insertOutboxMessages(this.tx, this.schemaName, [order], this.wakeupSignal);
  }
}
