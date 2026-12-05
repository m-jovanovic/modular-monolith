import { INVENTORY_SCHEMA } from "./schema.js";
import { OutboxWakeupSignal } from "../../../common/infrastructure/outbox.js";
import type { PgPool } from "../../../common/infrastructure/database.js";
import { PurchaseOrderRepository } from "./purchase-order-repository.js";
import { StockRepository } from "./stock-repository.js";
import { runInSchemaTransaction } from "../../../common/infrastructure/database.js";
/** The inventory module database: runs a unit of work inside one `inventory` schema transaction. */
export class InventoryDb {
  public constructor(
    private readonly pool: PgPool,
    private readonly wakeupSignal: OutboxWakeupSignal,
  ) {}

  public async runInTransaction<T>(work: (stock: StockRepository, orders: PurchaseOrderRepository) => Promise<T>): Promise<T> {
    return runInSchemaTransaction(this.pool, INVENTORY_SCHEMA, async (tx) => {
      const repo = new StockRepository(INVENTORY_SCHEMA, tx, this.wakeupSignal);
      return work(repo, new PurchaseOrderRepository(tx.client));
    });
  }
}
