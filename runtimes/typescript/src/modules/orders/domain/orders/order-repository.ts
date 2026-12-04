import type { CustomerRepository } from "../customers/customer-repository.js";
import type { Order } from "./order.js";

export interface OrderRepository {
  getById(id: string): Promise<Order | null>;
  insert(order: Order): Promise<void>;
  update(order: Order): Promise<void>;
}

export interface OrdersUnitOfWork {
  runInTransaction<T>(
    work: (repos: { customers: CustomerRepository; orders: OrderRepository }) => Promise<T>,
  ): Promise<T>;
}
