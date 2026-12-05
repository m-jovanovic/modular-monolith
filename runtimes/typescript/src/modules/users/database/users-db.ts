import { OutboxWakeupSignal } from "../../../common/infrastructure/outbox.js";
import type { PgPool } from "../../../common/infrastructure/database.js";
import { USERS_SCHEMA } from "./schema.js";
import { UserRepository } from "./user-repository.js";
import { runInSchemaTransaction } from "../../../common/infrastructure/database.js";
/** The users module database: runs a unit of work inside one `users` schema transaction. */
export class UsersDb {
  public constructor(
    private readonly pool: PgPool,
    private readonly wakeupSignal: OutboxWakeupSignal,
  ) {}

  public async runInTransaction<T>(work: (repo: UserRepository) => Promise<T>): Promise<T> {
    return runInSchemaTransaction(this.pool, USERS_SCHEMA, async (tx) => {
      const repo = new UserRepository(this.pool, USERS_SCHEMA, this.wakeupSignal, tx);
      return work(repo);
    });
  }
}
