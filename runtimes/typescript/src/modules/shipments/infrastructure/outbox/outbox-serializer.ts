import { OutboxSerializerRegistry } from "../../../../common/infrastructure/index.js";

export function createShipmentsOutboxSerializer(): OutboxSerializerRegistry {
  const serializer = new OutboxSerializerRegistry();
  serializer.register("Shipments.ShipmentDispatchedDomainEvent", (raw) => ({
    id: String(raw["id"]),
    eventType: "Shipments.ShipmentDispatchedDomainEvent",
    occurredOnUtc: new Date(String(raw["occurredOnUtc"])),
    shipmentId: String(raw["shipmentId"]),
    shipmentNumber: String(raw["shipmentNumber"]),
    orderId: String(raw["orderId"]),
    carrier: String(raw["carrier"]),
    trackingCode: String(raw["trackingCode"]),
  }));
  serializer.register("Shipments.ShipmentDeliveredDomainEvent", (raw) => ({
    id: String(raw["id"]),
    eventType: "Shipments.ShipmentDeliveredDomainEvent",
    occurredOnUtc: new Date(String(raw["occurredOnUtc"])),
    shipmentId: String(raw["shipmentId"]),
    shipmentNumber: String(raw["shipmentNumber"]),
    orderId: String(raw["orderId"]),
    deliveredAtUtc: new Date(String(raw["deliveredAtUtc"])),
  }));
  return serializer;
}
