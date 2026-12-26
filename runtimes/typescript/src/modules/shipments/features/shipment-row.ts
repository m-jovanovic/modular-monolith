import { toIsoUtc } from "../../../common/timestamps.js";
export interface ShipmentItemResponse {
  readonly id: string;
  readonly productId: string;
  readonly sku: string;
  readonly productName: string;
  readonly quantity: number;
}

export interface ShipmentResponse {
  readonly id: string;
  readonly shipmentNumber: string;
  readonly orderId: string;
  readonly orderNumber: string;
  readonly recipientName: string;
  readonly shippingStreet: string;
  readonly shippingCity: string;
  readonly shippingCountry: string;
  readonly shippingPostalCode: string;
  readonly status: string;
  readonly carrier: string | null;
  readonly trackingCode: string | null;
  readonly createdAtUtc: string;
  readonly dispatchedAtUtc: string | null;
  readonly deliveredAtUtc: string | null;
  readonly items: readonly ShipmentItemResponse[];
}


export interface ShipmentHeadSqlRow extends Record<string, unknown> {
  id: string;
  shipment_number: string;
  order_id: string;
  order_number: string;
  recipient_name: string;
  shipping_street: string;
  shipping_city: string;
  shipping_country: string;
  shipping_postal_code: string;
  status: string;
  carrier: string | null;
  tracking_code: string | null;
  created_at_utc: Date | string;
  dispatched_at_utc: Date | string | null;
  delivered_at_utc: Date | string | null;
  items: ShipmentItemResponse[] | null;
}

export const SHIPMENT_COLUMNS = `
  s.id, s.shipment_number, s.order_id, s.order_number, s.recipient_name,
  s.shipping_street, s.shipping_city, s.shipping_country, s.shipping_postal_code,
  s.status, s.carrier, s.tracking_code, s.created_at_utc, s.dispatched_at_utc, s.delivered_at_utc`;

export function shipmentItemsJson(shipmentId: "s.id" | "p.id"): string {
  return `(SELECT json_agg(json_build_object(
            'id', si.id, 'productId', si.product_id, 'sku', si.sku,
            'productName', si.product_name, 'quantity', si.quantity
          ) ORDER BY si.sku)
     FROM shipments.shipment_items si
     WHERE si.shipment_id = ${shipmentId})`;
}

export function mapShipmentHead(row: ShipmentHeadSqlRow): ShipmentResponse {
  return {
    id: row.id,
    shipmentNumber: row.shipment_number,
    orderId: row.order_id,
    orderNumber: row.order_number,
    recipientName: row.recipient_name,
    shippingStreet: row.shipping_street,
    shippingCity: row.shipping_city,
    shippingCountry: row.shipping_country,
    shippingPostalCode: row.shipping_postal_code,
    status: row.status,
    carrier: row.carrier ?? null,
    trackingCode: row.tracking_code ?? null,
    createdAtUtc: toIsoUtc(row.created_at_utc),
    dispatchedAtUtc: row.dispatched_at_utc ? toIsoUtc(row.dispatched_at_utc) : null,
    deliveredAtUtc: row.delivered_at_utc ? toIsoUtc(row.delivered_at_utc) : null,
    items: row.items ?? [],
  };
}
