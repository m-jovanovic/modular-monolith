import { OutboxWakeupSignal } from "../../../common/infrastructure/outbox.js";
import type { PgPool } from "../../../common/infrastructure/database.js";
import { SHIPMENTS_SCHEMA } from "./schema.js";
import { ShipmentRepository } from "./shipment-repository.js";
import { runInSchemaTransaction } from "../../../common/infrastructure/database.js";
/** The shipments module database: runs a unit of work inside one `shipments` schema transaction. */
export class ShipmentsDb {
  public constructor(
    private readonly pool: PgPool,
    private readonly wakeupSignal: OutboxWakeupSignal,
  ) {}

  public async runInTransaction<T>(work: (repo: ShipmentRepository) => Promise<T>): Promise<T> {
    return runInSchemaTransaction(this.pool, SHIPMENTS_SCHEMA, async (tx) => {
      const repo = new ShipmentRepository(SHIPMENTS_SCHEMA, tx, this.wakeupSignal);
      return work(repo);
    });
  }
}
