import { OutboxSerializerRegistry } from "../../../../common/infrastructure/index.js";
import type { ReservedLineSnapshot } from "../../domain/index.js";

export function createInventoryOutboxSerializer(): OutboxSerializerRegistry {
  const serializer = new OutboxSerializerRegistry();
  serializer.register("Inventory.OrderStockReservedDomainEvent", (raw) => ({
    id: String(raw["id"]),
    eventType: "Inventory.OrderStockReservedDomainEvent",
    occurredOnUtc: new Date(String(raw["occurredOnUtc"])),
    customerId: typeof raw["customerId"] === "string" ? raw["customerId"] : null,
    orderId: String(raw["orderId"]),
    orderNumber: String(raw["orderNumber"]),
    recipientName: String(raw["recipientName"]),
    shippingStreet: String(raw["shippingStreet"]),
    shippingCity: String(raw["shippingCity"]),
    shippingCountry: String(raw["shippingCountry"]),
    shippingPostalCode: String(raw["shippingPostalCode"]),
    reservedItems: ((raw["reservedItems"] as ReservedLineSnapshot[] | undefined) ?? []).map(
      (i) => ({
        productId: String(i.productId),
        sku: String(i.sku),
        productName: String(i.productName),
        quantity: Number(i.quantity),
      }),
    ),
  }));
  serializer.register("Inventory.OrderStockRejectedDomainEvent", (raw) => ({
    id: String(raw["id"]),
    eventType: "Inventory.OrderStockRejectedDomainEvent",
    occurredOnUtc: new Date(String(raw["occurredOnUtc"])),
    orderId: String(raw["orderId"]),
    orderNumber: String(raw["orderNumber"]),
    reason: String(raw["reason"]),
  }));
  serializer.register("Inventory.LowStockDetectedDomainEvent", (raw) => ({
    id: String(raw["id"]),
    eventType: "Inventory.LowStockDetectedDomainEvent",
    occurredOnUtc: new Date(String(raw["occurredOnUtc"])),
    productId: String(raw["productId"]),
    sku: String(raw["sku"]),
    productName: String(raw["productName"]),
    availableQuantity: Number(raw["availableQuantity"]),
    reorderThreshold: Number(raw["reorderThreshold"]),
  }));
  return serializer;
}
