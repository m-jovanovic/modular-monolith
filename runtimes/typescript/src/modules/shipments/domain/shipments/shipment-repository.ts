import type { Shipment } from "./shipment.js";

export interface ShipmentRepository {
  getById(id: string): Promise<Shipment | null>;
  getByOrderId(orderId: string): Promise<Shipment | null>;
  insert(shipment: Shipment): Promise<void>;
  update(shipment: Shipment): Promise<void>;
}

export interface ShipmentsUnitOfWork {
  runInTransaction<T>(work: (repo: ShipmentRepository) => Promise<T>): Promise<T>;
}
