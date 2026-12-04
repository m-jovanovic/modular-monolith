import { OutboxSerializerRegistry } from "../../../../common/infrastructure/index.js";
import type { OrderLineSnapshot } from "../../domain/index.js";

export function createOrdersOutboxSerializer(): OutboxSerializerRegistry {
  const serializer = new OutboxSerializerRegistry();
  serializer.register("Orders.OrderPlacedDomainEvent", (raw) => ({
    id: String(raw["id"]),
    eventType: "Orders.OrderPlacedDomainEvent",
    occurredOnUtc: new Date(String(raw["occurredOnUtc"])),
    orderId: String(raw["orderId"]),
    orderNumber: String(raw["orderNumber"]),
    customerId: String(raw["customerId"]),
    customerName: String(raw["customerName"]),
    customerEmail: String(raw["customerEmail"]),
    shippingStreet: String(raw["shippingStreet"]),
    shippingCity: String(raw["shippingCity"]),
    shippingCountry: String(raw["shippingCountry"]),
    shippingPostalCode: String(raw["shippingPostalCode"]),
    items: ((raw["items"] as OrderLineSnapshot[] | undefined) ?? []).map((i) => ({
      productId: String(i.productId),
      sku: String(i.sku),
      productName: String(i.productName),
      quantity: Number(i.quantity),
      unitPrice: Number(i.unitPrice),
    })),
  }));
  serializer.register("Orders.OrderCancelledDomainEvent", (raw) => ({
    id: String(raw["id"]),
    eventType: "Orders.OrderCancelledDomainEvent",
    occurredOnUtc: new Date(String(raw["occurredOnUtc"])),
    orderId: String(raw["orderId"]),
    orderNumber: String(raw["orderNumber"]),
    reason: String(raw["reason"]),
  }));
  return serializer;
}
