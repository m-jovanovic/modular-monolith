import { CustomerRepository } from "./customer-repository.js";
import { ORDERS_SCHEMA } from "./schema.js";
import { OrderRepository } from "./order-repository.js";
import { OutboxWakeupSignal } from "../../../common/infrastructure/outbox.js";
import type { PgPool } from "../../../common/infrastructure/database.js";
import { runInSchemaTransaction } from "../../../common/infrastructure/database.js";
/** The orders module database: runs a unit of work inside one `orders` schema transaction. */
export class OrdersDb {
  public constructor(
    private readonly pool: PgPool,
    private readonly wakeupSignal: OutboxWakeupSignal,
  ) {}

  public async runInTransaction<T>(
    work: (repos: { customers: CustomerRepository; orders: OrderRepository }) => Promise<T>,
  ): Promise<T> {
    return runInSchemaTransaction(this.pool, ORDERS_SCHEMA, async (tx) => {
      const customers = new CustomerRepository(tx);
      const orders = new OrderRepository(ORDERS_SCHEMA, tx, this.wakeupSignal);
      return work({ customers, orders });
    });
  }
}
