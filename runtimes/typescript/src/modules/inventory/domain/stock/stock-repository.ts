import type { StockReservation } from "../reservations/stock-reservation.js";
import type { StockItem } from "./stock-item.js";
import type { StockMovement } from "./stock-movement.js";

export interface StockRepository {
  getByProductId(productId: string): Promise<StockItem | null>;
  getByProductIdsForUpdate(productIds: readonly string[]): Promise<ReadonlyMap<string, StockItem>>;
  getReservationByOrderId(orderId: string): Promise<StockReservation | null>;
  insertStockItem(item: StockItem): Promise<void>;
  updateStockItem(item: StockItem): Promise<void>;
  insertMovement(movement: StockMovement): Promise<void>;
  insertReservation(reservation: StockReservation): Promise<void>;
  updateReservation(reservation: StockReservation): Promise<void>;
}

export interface InventoryUnitOfWork {
  runInTransaction<T>(work: (repo: StockRepository) => Promise<T>): Promise<T>;
}
