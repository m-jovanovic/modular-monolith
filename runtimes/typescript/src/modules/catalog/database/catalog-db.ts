import { CATALOG_SCHEMA } from "./schema.js";
import { CategoryRepository } from "./category-repository.js";
import { OutboxWakeupSignal } from "../../../common/infrastructure/outbox.js";
import type { PgPool } from "../../../common/infrastructure/database.js";
import { ProductRepository } from "./product-repository.js";
import { runInSchemaTransaction } from "../../../common/infrastructure/database.js";
/** The catalog module database: runs a unit of work inside one `catalog` schema transaction. */
export class CatalogDb {
  public constructor(
    private readonly pool: PgPool,
    private readonly wakeupSignal: OutboxWakeupSignal,
  ) {}

  public async runInTransaction<T>(
    work: (repos: { categories: CategoryRepository; products: ProductRepository }) => Promise<T>,
  ): Promise<T> {
    return runInSchemaTransaction(this.pool, CATALOG_SCHEMA, async (tx) => {
      const categories = new CategoryRepository(this.pool, CATALOG_SCHEMA, tx);
      const products = new ProductRepository(CATALOG_SCHEMA, tx, this.wakeupSignal);
      return work({ categories, products });
    });
  }
}
