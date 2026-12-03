import type { Hono } from "hono";
import type {
  Clock,
  CommandHandler,
  DbQueryExecutor,
  DomainEventHandler,
  IEventBus,
  QueryHandler,
} from "../../../common/application/index.js";
import {
  ModuleOutboxProcessor,
  type ModuleSchemaRegistry,
  type OutboxActivityTracker,
  OutboxSerializerRegistry,
  OutboxWakeupSignal,
  type PgPool,
  type PgPoolClient,
  type SchemaTransactionContext,
  applyModuleSchemaMigration,
  getActiveSchemaTransaction,
  insertOutboxMessages,
  runInSchemaTransaction,
} from "../../../common/infrastructure/index.js";
import type { OrbitHttpEnv } from "../../../common/presentation/index.js";
import {
  type CategoryResponse,
  type CreateCategoryCommand,
  type CreateProductCommand,
  type GetCategoriesQuery,
  createCreateCategoryCommandHandler,
  createCreateProductCommandHandler,
  createDiscontinueProductCommandHandler,
  createGetCategoriesQueryHandler,
  createGetProductByIdQueryHandler,
  createProductDiscontinuedDomainEventHandler,
  createProductPriceUpdatedDomainEventHandler,
  createProductPublishedDomainEventHandler,
  createPublishProductCommandHandler,
  createSearchProductsQueryHandler,
  createUpdateProductDetailsCommandHandler,
  createUpdateProductPriceCommandHandler,
} from "../application/index.js";
import {
  type CatalogUnitOfWork,
  Category,
  type CategoryRepository,
  Product,
  type ProductDiscontinuedDomainEvent,
  type ProductPriceUpdatedDomainEvent,
  type ProductPublishedDomainEvent,
  type ProductRepository,
  type ProductStatus,
} from "../domain/index.js";
import { createCatalogRouter } from "../presentation/index.js";
import type { ICatalogPublicApi, ProductSnapshot } from "../public-api/index.js";

export const CATALOG_SCHEMA = "catalog";

const CATALOG_DOMAIN_DDL = `
CREATE TABLE IF NOT EXISTS catalog.categories (
    id uuid PRIMARY KEY,
    slug varchar(80) NOT NULL,
    name varchar(120) NOT NULL,
    description varchar(500) NOT NULL,
    created_at_utc timestamptz NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_categories_slug ON catalog.categories (slug);

CREATE TABLE IF NOT EXISTS catalog.products (
    id uuid PRIMARY KEY,
    category_id uuid NOT NULL REFERENCES catalog.categories(id) ON DELETE RESTRICT,
    sku varchar(40) NOT NULL,
    name varchar(200) NOT NULL,
    description varchar(2000) NOT NULL,
    unit_price numeric(18,2) NOT NULL,
    currency varchar(3) NOT NULL,
    weight_grams integer NOT NULL,
    initial_stock_quantity integer NOT NULL,
    reorder_threshold integer NOT NULL,
    status varchar(30) NOT NULL,
    created_at_utc timestamptz NOT NULL,
    updated_at_utc timestamptz NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_products_sku ON catalog.products (sku);
CREATE INDEX IF NOT EXISTS ix_products_category_id ON catalog.products (category_id);
CREATE INDEX IF NOT EXISTS ix_products_status_category_id ON catalog.products (status, category_id);
`;

export async function migrateCatalogModule(pool: PgPool): Promise<void> {
  await applyModuleSchemaMigration({
    pool,
    schemaName: CATALOG_SCHEMA,
    version: "20261202105245_InitialCreate",
    domainDdlSql: CATALOG_DOMAIN_DDL,
  });
}

class PgCategoryRepository implements CategoryRepository {
  private readonly pool: PgPool;
  private readonly tx: SchemaTransactionContext;

  public constructor(pool: PgPool, tx: SchemaTransactionContext) {
    this.pool = pool;
    this.tx = tx;
  }

  private get runner(): PgPool | PgPoolClient {
    return this.tx.client ?? getActiveSchemaTransaction(CATALOG_SCHEMA)?.client ?? this.pool;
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

interface ProductDbRow {
  id: string;
  category_id: string;
  sku: string;
  name: string;
  description: string;
  unit_price: string | number;
  currency: string;
  weight_grams: number | string;
  initial_stock_quantity: number | string;
  reorder_threshold: number | string;
  status: ProductStatus;
  created_at_utc: Date | string;
  updated_at_utc: Date | string;
}

class PgProductRepository implements ProductRepository {
  private readonly tx: SchemaTransactionContext;
  private readonly wakeupSignal: OutboxWakeupSignal;

  public constructor(tx: SchemaTransactionContext, wakeupSignal: OutboxWakeupSignal) {
    this.tx = tx;
    this.wakeupSignal = wakeupSignal;
  }

  public async getById(id: string): Promise<Product | null> {
    const res = await this.tx.client.query<ProductDbRow>(
      `SELECT id, category_id, sku, name, description, unit_price, currency, weight_grams,
              initial_stock_quantity, reorder_threshold, status, created_at_utc, updated_at_utc
       FROM catalog.products
       WHERE id = $1::uuid`,
      [id],
    );
    const row = res.rows[0];
    if (!row) {
      return null;
    }
    return Product.rehydrate({
      id: row.id,
      categoryId: row.category_id,
      sku: row.sku,
      name: row.name,
      description: row.description,
      unitPrice: Number(row.unit_price),
      currency: row.currency,
      weightGrams: Number(row.weight_grams),
      initialStockQuantity: Number(row.initial_stock_quantity),
      reorderThreshold: Number(row.reorder_threshold),
      status: row.status,
      createdAtUtc: new Date(row.created_at_utc),
      updatedAtUtc: new Date(row.updated_at_utc),
    });
  }

  public async existsBySku(sku: string): Promise<boolean> {
    const res = await this.tx.client.query(
      "SELECT 1 FROM catalog.products WHERE sku = $1 LIMIT 1",
      [sku],
    );
    return Boolean(res.rowCount && res.rowCount > 0);
  }

  public async insert(product: Product): Promise<void> {
    await this.tx.client.query(
      `INSERT INTO catalog.products (
         id, category_id, sku, name, description, unit_price, currency,
         weight_grams, initial_stock_quantity, reorder_threshold, status,
         created_at_utc, updated_at_utc
       ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13)`,
      [
        product.id,
        product.categoryId,
        product.sku,
        product.name,
        product.description,
        product.unitPrice,
        product.currency,
        product.weightGrams,
        product.initialStockQuantity,
        product.reorderThreshold,
        product.status,
        product.createdAtUtc,
        product.updatedAtUtc,
      ],
    );

    await insertOutboxMessages(this.tx, CATALOG_SCHEMA, [product], this.wakeupSignal);
  }

  public async update(product: Product): Promise<void> {
    await this.tx.client.query(
      `UPDATE catalog.products
       SET name = $2,
           description = $3,
           unit_price = $4,
           weight_grams = $5,
           status = $6,
           updated_at_utc = $7
       WHERE id = $1::uuid`,
      [
        product.id,
        product.name,
        product.description,
        product.unitPrice,
        product.weightGrams,
        product.status,
        product.updatedAtUtc,
      ],
    );

    await insertOutboxMessages(this.tx, CATALOG_SCHEMA, [product], this.wakeupSignal);
  }
}

class PgCatalogPublicApi implements ICatalogPublicApi {
  private readonly pool: PgPool;

  public constructor(pool: PgPool) {
    this.pool = pool;
  }

  public async getActiveProductsByIds(
    productIds: readonly string[],
  ): Promise<ReadonlyMap<string, ProductSnapshot>> {
    if (productIds.length === 0) {
      return new Map();
    }

    const res = await this.pool.query<{
      id: string;
      sku: string;
      name: string;
      unit_price: string | number;
      currency: string;
      weight_grams: number | string;
    }>(
      `SELECT id, sku, name, unit_price, currency, weight_grams
       FROM catalog.products
       WHERE id = ANY($1::uuid[]) AND status = 'Active'`,
      [[...productIds]],
    );

    const map = new Map<string, ProductSnapshot>();
    for (const row of res.rows) {
      map.set(row.id.toLowerCase(), {
        productId: row.id,
        sku: row.sku,
        name: row.name,
        unitPrice: Number(row.unit_price),
        currency: row.currency,
        weightGrams: Number(row.weight_grams),
      });
    }
    return map;
  }
}

export interface CatalogModuleRegistration {
  readonly router: Hono<OrbitHttpEnv>;
  readonly outboxProcessor: ModuleOutboxProcessor;
  readonly catalogPublicApi: ICatalogPublicApi;
  readonly getCategoriesHandler: QueryHandler<GetCategoriesQuery, readonly CategoryResponse[]>;
  readonly createCategoryHandler: CommandHandler<CreateCategoryCommand, string>;
  readonly createProductHandler: CommandHandler<CreateProductCommand, string>;
}

export function registerCatalogModule(deps: {
  pool: PgPool;
  dbQuery: DbQueryExecutor;
  eventBus: IEventBus;
  clock: Clock;
  schemaRegistry: ModuleSchemaRegistry;
  outboxActivityTracker: OutboxActivityTracker;
}): CatalogModuleRegistration {
  deps.schemaRegistry.register({
    moduleName: "Catalog",
    schemaName: CATALOG_SCHEMA,
    dbContext: "CatalogDbContext",
  });

  const wakeupSignal = new OutboxWakeupSignal();
  const unitOfWork: CatalogUnitOfWork = {
    async runInTransaction<T>(
      work: (repos: { categories: CategoryRepository; products: ProductRepository }) => Promise<T>,
    ): Promise<T> {
      return runInSchemaTransaction(deps.pool, CATALOG_SCHEMA, async (tx) => {
        const categories = new PgCategoryRepository(deps.pool, tx);
        const products = new PgProductRepository(tx, wakeupSignal);
        return work({ categories, products });
      });
    },
  };

  const getCategoriesHandler = createGetCategoriesQueryHandler(deps.dbQuery);
  const createCategoryHandler = createCreateCategoryCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });
  const searchProductsHandler = createSearchProductsQueryHandler(deps.dbQuery);
  const getProductByIdHandler = createGetProductByIdQueryHandler(deps.dbQuery);
  const createProductHandler = createCreateProductCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });
  const publishProductHandler = createPublishProductCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });
  const updateProductDetailsHandler = createUpdateProductDetailsCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });
  const updateProductPriceHandler = createUpdateProductPriceCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });
  const discontinueProductHandler = createDiscontinueProductCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });

  const serializer = new OutboxSerializerRegistry();
  serializer.register("Catalog.ProductPublishedDomainEvent", (raw) => ({
    id: String(raw["id"]),
    eventType: "Catalog.ProductPublishedDomainEvent",
    occurredOnUtc: new Date(String(raw["occurredOnUtc"])),
    productId: String(raw["productId"]),
    sku: String(raw["sku"]),
    name: String(raw["name"]),
    unitPrice: Number(raw["unitPrice"]),
    currency: String(raw["currency"]),
    initialStockQuantity: Number(raw["initialStockQuantity"]),
    reorderThreshold: Number(raw["reorderThreshold"]),
  }));
  serializer.register("Catalog.ProductPriceUpdatedDomainEvent", (raw) => ({
    id: String(raw["id"]),
    eventType: "Catalog.ProductPriceUpdatedDomainEvent",
    occurredOnUtc: new Date(String(raw["occurredOnUtc"])),
    productId: String(raw["productId"]),
    sku: String(raw["sku"]),
    previousUnitPrice: Number(raw["previousUnitPrice"]),
    newUnitPrice: Number(raw["newUnitPrice"]),
    currency: String(raw["currency"]),
  }));
  serializer.register("Catalog.ProductDiscontinuedDomainEvent", (raw) => ({
    id: String(raw["id"]),
    eventType: "Catalog.ProductDiscontinuedDomainEvent",
    occurredOnUtc: new Date(String(raw["occurredOnUtc"])),
    productId: String(raw["productId"]),
    sku: String(raw["sku"]),
  }));

  const domainHandlers: readonly DomainEventHandler[] = [
    createProductPublishedDomainEventHandler({
      eventBus: deps.eventBus,
    }) as DomainEventHandler<ProductPublishedDomainEvent> as DomainEventHandler,
    createProductPriceUpdatedDomainEventHandler({
      eventBus: deps.eventBus,
    }) as DomainEventHandler<ProductPriceUpdatedDomainEvent> as DomainEventHandler,
    createProductDiscontinuedDomainEventHandler({
      eventBus: deps.eventBus,
    }) as DomainEventHandler<ProductDiscontinuedDomainEvent> as DomainEventHandler,
  ];

  const outboxProcessor = new ModuleOutboxProcessor({
    pool: deps.pool,
    schemaName: CATALOG_SCHEMA,
    contextName: "CatalogDbContext",
    signal: wakeupSignal,
    serializer,
    activityTracker: deps.outboxActivityTracker,
    handlers: domainHandlers,
  });

  const router = createCatalogRouter({
    getCategoriesHandler,
    createCategoryHandler,
    searchProductsHandler,
    getProductByIdHandler,
    createProductHandler,
    publishProductHandler,
    updateProductDetailsHandler,
    updateProductPriceHandler,
    discontinueProductHandler,
  });

  const catalogPublicApi = new PgCatalogPublicApi(deps.pool);

  return {
    router,
    outboxProcessor,
    catalogPublicApi,
    getCategoriesHandler,
    createCategoryHandler,
    createProductHandler,
  };
}
