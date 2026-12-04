import type { Customer } from "./customer.js";

export interface CustomerRepository {
  getById(id: string): Promise<Customer | null>;
  insert(customer: Customer): Promise<void>;
  update(customer: Customer): Promise<void>;
}
