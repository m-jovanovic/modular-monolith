import {
  type PgPool,
  type PgPoolClient,
  type SchemaTransactionContext,
  getActiveSchemaTransaction,
} from "../../../../common/infrastructure/index.js";
import { Category, type CategoryRepository } from "../../domain/index.js";

export class PgCategoryRepository implements CategoryRepository {
  private readonly pool: PgPool;
  private readonly schemaName: string;
  private readonly tx: SchemaTransactionContext;

  public constructor(pool: PgPool, schemaName: string, tx: SchemaTransactionContext) {
    this.pool = pool;
    this.schemaName = schemaName;
    this.tx = tx;
  }

  private get runner(): PgPool | PgPoolClient {
    return this.tx.client ?? getActiveSchemaTransaction(this.schemaName)?.client ?? this.pool;
  }

  public async getById(id: string): Promise<Category | null> {
    const res = await this.runner.query<{
      id: string;
      slug: string;
      name: string;
      description: string;
      created_at_utc: Date | string;
    }>(
      `SELECT id, slug, name, description, created_at_utc
       FROM catalog.categories
       WHERE id = $1::uuid`,
      [id],
    );
    const row = res.rows[0];
    if (!row) {
      return null;
    }
    return Category.rehydrate({
      id: row.id,
      slug: row.slug,
      name: row.name,
      description: row.description,
      createdAtUtc: new Date(row.created_at_utc),
    });
  }

  public async existsBySlug(slug: string): Promise<boolean> {
    const res = await this.runner.query(
      "SELECT 1 FROM catalog.categories WHERE slug = $1 LIMIT 1",
      [slug],
    );
    return Boolean(res.rowCount && res.rowCount > 0);
  }

  public async insert(category: Category): Promise<void> {
    await this.tx.client.query(
      `INSERT INTO catalog.categories (id, slug, name, description, created_at_utc)
       VALUES ($1, $2, $3, $4, $5)`,
      [category.id, category.slug, category.name, category.description, category.createdAtUtc],
    );
  }
}
