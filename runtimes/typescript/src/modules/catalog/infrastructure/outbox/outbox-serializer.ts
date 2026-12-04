import { OutboxSerializerRegistry } from "../../../../common/infrastructure/index.js";

export function createCatalogOutboxSerializer(): OutboxSerializerRegistry {
  const serializer = new OutboxSerializerRegistry();
  serializer.register("Catalog.ProductPublishedDomainEvent", (raw) => ({
    id: String(raw["id"]),
    eventType: "Catalog.ProductPublishedDomainEvent",
    occurredOnUtc: new Date(String(raw["occurredOnUtc"])),
    productId: String(raw["productId"]),
    sku: String(raw["sku"]),
    name: String(raw["name"]),
    unitPrice: Number(raw["unitPrice"]),
    currency: String(raw["currency"]),
    initialStockQuantity: Number(raw["initialStockQuantity"]),
    reorderThreshold: Number(raw["reorderThreshold"]),
  }));
  serializer.register("Catalog.ProductPriceUpdatedDomainEvent", (raw) => ({
    id: String(raw["id"]),
    eventType: "Catalog.ProductPriceUpdatedDomainEvent",
    occurredOnUtc: new Date(String(raw["occurredOnUtc"])),
    productId: String(raw["productId"]),
    sku: String(raw["sku"]),
    previousUnitPrice: Number(raw["previousUnitPrice"]),
    newUnitPrice: Number(raw["newUnitPrice"]),
    currency: String(raw["currency"]),
  }));
  serializer.register("Catalog.ProductDiscontinuedDomainEvent", (raw) => ({
    id: String(raw["id"]),
    eventType: "Catalog.ProductDiscontinuedDomainEvent",
    occurredOnUtc: new Date(String(raw["occurredOnUtc"])),
    productId: String(raw["productId"]),
    sku: String(raw["sku"]),
  }));
  return serializer;
}
