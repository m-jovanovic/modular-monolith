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
  OutboxWakeupSignal,
  type PgPool,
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
import type {
  CatalogUnitOfWork,
  CategoryRepository,
  ProductDiscontinuedDomainEvent,
  ProductPriceUpdatedDomainEvent,
  ProductPublishedDomainEvent,
  ProductRepository,
} from "../domain/index.js";
import { createCatalogRouter } from "../presentation/index.js";
import type { ICatalogPublicApi } from "../public-api/index.js";
import { PgCategoryRepository } from "./categories/category-repository.js";
import { migrateCatalogModule } from "./database/migrations.js";
import { CATALOG_SCHEMA } from "./database/schema.js";
import { createCatalogOutboxSerializer } from "./outbox/outbox-serializer.js";
import { PgProductRepository } from "./products/product-repository.js";
import { PgCatalogPublicApi } from "./public-api/catalog-public-api.js";

export { CATALOG_SCHEMA, migrateCatalogModule };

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
        const categories = new PgCategoryRepository(deps.pool, CATALOG_SCHEMA, tx);
        const products = new PgProductRepository(CATALOG_SCHEMA, tx, wakeupSignal);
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

  const serializer = createCatalogOutboxSerializer();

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
