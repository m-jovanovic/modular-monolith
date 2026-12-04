import type { Hono } from "hono";
import type {
  Clock,
  DbQueryExecutor,
  DomainEventHandler,
  IEventBus,
} from "../../../common/application/index.js";
import type { TopicSubscriptionRegistry } from "../../../common/event-bus/index.js";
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
  createAdjustStockCommandHandler,
  createCreatePurchaseOrderCommandHandler,
  createReceivePurchaseOrderCommandHandler,
  createCancelPurchaseOrderCommandHandler,
  createGetPurchaseOrdersQueryHandler,
  createCommitDispatchedStockCommandHandler,
  createGetStockByProductQueryHandler,
  createGetStockItemsQueryHandler,
  createGetStockMovementsQueryHandler,
  createLowStockDetectedDomainEventHandler,
  createMarkStockDiscontinuedCommandHandler,
  createOrderStockRejectedDomainEventHandler,
  createOrderStockReservedDomainEventHandler,
  createProvisionStockItemCommandHandler,
  createReleaseOrderStockCommandHandler,
  createReserveOrderStockCommandHandler,
  createRestockItemCommandHandler,
} from "../application/index.js";
import type {
  InventoryUnitOfWork,
  PurchaseOrderRepository,
  LowStockDetectedDomainEvent,
  OrderStockRejectedDomainEvent,
  OrderStockReservedDomainEvent,
  StockRepository,
} from "../domain/index.js";
import { createInventoryRouter } from "../presentation/index.js";
import { migrateInventoryModule } from "./database/migrations.js";
import { INVENTORY_SCHEMA } from "./database/schema.js";
import { registerInventoryInboxSubscriptions } from "./inbox/subscriptions.js";
import { createInventoryOutboxSerializer } from "./outbox/outbox-serializer.js";
import { PgStockRepository } from "./stock/stock-repository.js";
import { PgPurchaseOrderRepository } from "./purchase-orders/purchase-order-repository.js";

export { INVENTORY_SCHEMA, migrateInventoryModule };

export interface InventoryModuleRegistration {
  readonly router: Hono<OrbitHttpEnv>;
  readonly outboxProcessor: ModuleOutboxProcessor;
}

export function registerInventoryModule(deps: {
  pool: PgPool;
  dbQuery: DbQueryExecutor;
  eventBus: IEventBus;
  subscriptionRegistry: TopicSubscriptionRegistry;
  clock: Clock;
  schemaRegistry: ModuleSchemaRegistry;
  outboxActivityTracker: OutboxActivityTracker;
}): InventoryModuleRegistration {
  deps.schemaRegistry.register({
    moduleName: "Inventory",
    schemaName: INVENTORY_SCHEMA,
    dbContext: "InventoryDbContext",
  });

  const wakeupSignal = new OutboxWakeupSignal();
  const unitOfWork: InventoryUnitOfWork = {
    async runInTransaction<T>(work: (stock: StockRepository, orders: PurchaseOrderRepository) => Promise<T>): Promise<T> {
      return runInSchemaTransaction(deps.pool, INVENTORY_SCHEMA, async (tx) => {
        const repo = new PgStockRepository(INVENTORY_SCHEMA, tx, wakeupSignal);
        return work(repo, new PgPurchaseOrderRepository(tx.client));
      });
    },
  };

  const provisionStockItemHandler = createProvisionStockItemCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });
  const restockItemHandler = createRestockItemCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });
  const adjustStockHandler = createAdjustStockCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });
  const reserveOrderStockHandler = createReserveOrderStockCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });
  const releaseOrderStockHandler = createReleaseOrderStockCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });
  const commitDispatchedStockHandler = createCommitDispatchedStockCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });
  const markStockDiscontinuedHandler = createMarkStockDiscontinuedCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });

  const getStockItemsHandler = createGetStockItemsQueryHandler(deps.dbQuery);
  const getStockByProductHandler = createGetStockByProductQueryHandler(deps.dbQuery);
  const getStockMovementsHandler = createGetStockMovementsQueryHandler(deps.dbQuery);

  const serializer = createInventoryOutboxSerializer();

  const domainHandlers: readonly DomainEventHandler[] = [
    createOrderStockReservedDomainEventHandler({
      eventBus: deps.eventBus,
    }) as DomainEventHandler<OrderStockReservedDomainEvent> as DomainEventHandler,
    createOrderStockRejectedDomainEventHandler({
      eventBus: deps.eventBus,
    }) as DomainEventHandler<OrderStockRejectedDomainEvent> as DomainEventHandler,
    createLowStockDetectedDomainEventHandler({
      eventBus: deps.eventBus,
    }) as DomainEventHandler<LowStockDetectedDomainEvent> as DomainEventHandler,
  ];

  const outboxProcessor = new ModuleOutboxProcessor({
    pool: deps.pool,
    schemaName: INVENTORY_SCHEMA,
    contextName: "InventoryDbContext",
    signal: wakeupSignal,
    serializer,
    activityTracker: deps.outboxActivityTracker,
    handlers: domainHandlers,
  });

  registerInventoryInboxSubscriptions({
    pool: deps.pool,
    schemaName: INVENTORY_SCHEMA,
    subscriptionRegistry: deps.subscriptionRegistry,
    provisionStockItemHandler,
    markStockDiscontinuedHandler,
    reserveOrderStockHandler,
    releaseOrderStockHandler,
    commitDispatchedStockHandler,
  });

  const router = createInventoryRouter({
    createPurchaseOrderHandler: createCreatePurchaseOrderCommandHandler({ unitOfWork, clock: deps.clock }),
    receivePurchaseOrderHandler: createReceivePurchaseOrderCommandHandler({ unitOfWork, clock: deps.clock }),
    cancelPurchaseOrderHandler: createCancelPurchaseOrderCommandHandler({ unitOfWork, clock: deps.clock }),
    getPurchaseOrdersHandler: createGetPurchaseOrdersQueryHandler(deps.dbQuery),
    getStockItemsHandler,
    getStockByProductHandler,
    restockItemHandler,
    adjustStockHandler,
    getStockMovementsHandler,
  });

  return {
    router,
    outboxProcessor,
  };
}
