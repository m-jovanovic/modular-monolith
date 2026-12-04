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
import type { ICatalogPublicApi } from "../../catalog/public-api/index.js";
import {
  createCancelOrderCommandHandler,
  createConfirmOrderStockCommandHandler,
  createGetOrderByIdQueryHandler,
  createGetOrdersOverviewQueryHandler,
  createGetOrdersQueryHandler,
  createMarkOrderDeliveredCommandHandler,
  createMarkOrderShippedCommandHandler,
  createOrderCancelledDomainEventHandler,
  createOrderPlacedDomainEventHandler,
  createPlaceOrderCommandHandler,
  createRejectOrderStockCommandHandler,
  createUpsertCustomerCommandHandler,
} from "../application/index.js";
import type {
  CustomerRepository,
  OrderCancelledDomainEvent,
  OrderPlacedDomainEvent,
  OrderRepository,
  OrdersUnitOfWork,
} from "../domain/index.js";
import { createOrdersRouter } from "../presentation/index.js";
import { PgCustomerRepository } from "./customers/customer-repository.js";
import { migrateOrdersModule } from "./database/migrations.js";
import { ORDERS_SCHEMA } from "./database/schema.js";
import { registerOrdersInboxSubscriptions } from "./inbox/subscriptions.js";
import { PgOrderRepository } from "./orders/order-repository.js";
import { createOrdersOutboxSerializer } from "./outbox/outbox-serializer.js";

export { ORDERS_SCHEMA, migrateOrdersModule };

export interface OrdersModuleRegistration {
  readonly router: Hono<OrbitHttpEnv>;
  readonly outboxProcessor: ModuleOutboxProcessor;
}

export function registerOrdersModule(deps: {
  pool: PgPool;
  dbQuery: DbQueryExecutor;
  eventBus: IEventBus;
  subscriptionRegistry: TopicSubscriptionRegistry;
  catalogPublicApi: ICatalogPublicApi;
  clock: Clock;
  schemaRegistry: ModuleSchemaRegistry;
  outboxActivityTracker: OutboxActivityTracker;
}): OrdersModuleRegistration {
  deps.schemaRegistry.register({
    moduleName: "Orders",
    schemaName: ORDERS_SCHEMA,
    dbContext: "OrdersDbContext",
  });

  const wakeupSignal = new OutboxWakeupSignal();
  const unitOfWork: OrdersUnitOfWork = {
    async runInTransaction<T>(
      work: (repos: { customers: CustomerRepository; orders: OrderRepository }) => Promise<T>,
    ): Promise<T> {
      return runInSchemaTransaction(deps.pool, ORDERS_SCHEMA, async (tx) => {
        const customers = new PgCustomerRepository(tx);
        const orders = new PgOrderRepository(ORDERS_SCHEMA, tx, wakeupSignal);
        return work({ customers, orders });
      });
    },
  };

  const upsertCustomerHandler = createUpsertCustomerCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });
  const placeOrderHandler = createPlaceOrderCommandHandler({
    unitOfWork,
    catalogPublicApi: deps.catalogPublicApi,
    clock: deps.clock,
  });
  const cancelOrderHandler = createCancelOrderCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });
  const confirmOrderStockHandler = createConfirmOrderStockCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });
  const rejectOrderStockHandler = createRejectOrderStockCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });
  const markOrderShippedHandler = createMarkOrderShippedCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });
  const markOrderDeliveredHandler = createMarkOrderDeliveredCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });

  const getOrderByIdHandler = createGetOrderByIdQueryHandler(deps.dbQuery);
  const getOrdersHandler = createGetOrdersQueryHandler(deps.dbQuery);
  const getOrdersOverviewHandler = createGetOrdersOverviewQueryHandler(deps.dbQuery);

  const serializer = createOrdersOutboxSerializer();

  const domainHandlers: readonly DomainEventHandler[] = [
    createOrderPlacedDomainEventHandler({
      eventBus: deps.eventBus,
    }) as DomainEventHandler<OrderPlacedDomainEvent> as DomainEventHandler,
    createOrderCancelledDomainEventHandler({
      eventBus: deps.eventBus,
    }) as DomainEventHandler<OrderCancelledDomainEvent> as DomainEventHandler,
  ];

  const outboxProcessor = new ModuleOutboxProcessor({
    pool: deps.pool,
    schemaName: ORDERS_SCHEMA,
    contextName: "OrdersDbContext",
    signal: wakeupSignal,
    serializer,
    activityTracker: deps.outboxActivityTracker,
    handlers: domainHandlers,
  });

  registerOrdersInboxSubscriptions({
    pool: deps.pool,
    schemaName: ORDERS_SCHEMA,
    subscriptionRegistry: deps.subscriptionRegistry,
    unitOfWork,
    upsertCustomerHandler,
    confirmOrderStockHandler,
    rejectOrderStockHandler,
    markOrderShippedHandler,
    markOrderDeliveredHandler,
  });

  const router = createOrdersRouter({
    placeOrderHandler,
    getOrdersHandler,
    getOrderByIdHandler,
    getOrdersOverviewHandler,
    cancelOrderHandler,
  });

  return {
    router,
    outboxProcessor,
  };
}
