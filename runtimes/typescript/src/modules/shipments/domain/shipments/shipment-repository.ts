import type { Shipment } from "./shipment.js";

export interface ShipmentRepository {
  lockOrder(orderId: string): Promise<void>;
  isOrderCancelled(orderId: string): Promise<boolean>;
  recordCancellation(orderId: string): Promise<void>;
  getById(id: string): Promise<Shipment | null>;
  getByOrderId(orderId: string): Promise<Shipment | null>;
  insert(shipment: Shipment, customerId?: string | null): Promise<void>;
  update(shipment: Shipment): Promise<void>;
}

export interface ShipmentsUnitOfWork {
  runInTransaction<T>(work: (repo: ShipmentRepository) => Promise<T>): Promise<T>;
}
