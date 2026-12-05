export interface OrderItemResponse {
  readonly id: string;
  readonly productId: string;
  readonly sku: string;
  readonly productName: string;
  readonly quantity: number;
  readonly unitPrice: number;
  readonly lineTotal: number;
}

export interface OrderResponse {
  readonly id: string;
  readonly orderNumber: string;
  readonly customerId: string;
  readonly customerName: string;
  readonly customerEmail: string;
  readonly shippingStreet: string;
  readonly shippingCity: string;
  readonly shippingCountry: string;
  readonly shippingPostalCode: string;
  readonly currency: string;
  readonly totalAmount: number;
  readonly status: string;
  readonly carrier: string | null;
  readonly trackingCode: string | null;
  readonly rejectionReason: string | null;
  readonly cancellationReason: string | null;
  readonly createdAtUtc: string;
  readonly updatedAtUtc: string;
  readonly items: readonly OrderItemResponse[];
}


export interface OrderHeadSqlRow extends Record<string, unknown> {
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
  status: string;
  carrier: string | null;
  tracking_code: string | null;
  rejection_reason: string | null;
  cancellation_reason: string | null;
  created_at_utc: Date | string;
  updated_at_utc: Date | string;
}

export interface OrderItemSqlRow extends Record<string, unknown> {
  order_id: string;
  id: string;
  product_id: string;
  sku: string;
  product_name: string;
  quantity: number | string;
  unit_price: string | number;
  line_total: string | number;
}

export function mapOrderHead(row: OrderHeadSqlRow, items: readonly OrderItemResponse[]): OrderResponse {
  return {
    id: row.id,
    orderNumber: row.order_number,
    customerId: row.customer_id,
    customerName: row.customer_name,
    customerEmail: row.customer_email,
    shippingStreet: row.shipping_street,
    shippingCity: row.shipping_city,
    shippingCountry: row.shipping_country,
    shippingPostalCode: row.shipping_postal_code,
    currency: row.currency,
    totalAmount: Number(row.total_amount),
    status: row.status,
    carrier: row.carrier ?? null,
    trackingCode: row.tracking_code ?? null,
    rejectionReason: row.rejection_reason ?? null,
    cancellationReason: row.cancellation_reason ?? null,
    createdAtUtc: new Date(row.created_at_utc).toISOString(),
    updatedAtUtc: new Date(row.updated_at_utc).toISOString(),
    items,
  };
}
