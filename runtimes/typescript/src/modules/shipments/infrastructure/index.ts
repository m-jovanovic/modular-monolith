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
  createCancelShipmentByOrderCommandHandler,
  createConfirmShipmentDeliveryCommandHandler,
  createCreateShipmentForOrderCommandHandler,
  createDispatchShipmentCommandHandler,
  createGetShipmentByIdQueryHandler,
  createGetShipmentsQueryHandler,
  createMarkShipmentPackedCommandHandler,
  createShipmentDeliveredDomainEventHandler,
  createShipmentDispatchedDomainEventHandler,
  createStartShipmentPickingCommandHandler,
} from "../application/index.js";
import type {
  ShipmentDeliveredDomainEvent,
  ShipmentDispatchedDomainEvent,
  ShipmentRepository,
  ShipmentsUnitOfWork,
} from "../domain/index.js";
import { createShipmentsRouter } from "../presentation/index.js";
import { migrateShipmentsModule } from "./database/migrations.js";
import { SHIPMENTS_SCHEMA } from "./database/schema.js";
import { registerShipmentsInboxSubscriptions } from "./inbox/subscriptions.js";
import { createShipmentsOutboxSerializer } from "./outbox/outbox-serializer.js";
import { PgShipmentRepository } from "./shipments/shipment-repository.js";

export { SHIPMENTS_SCHEMA, migrateShipmentsModule };

export interface ShipmentsModuleRegistration {
  readonly router: Hono<OrbitHttpEnv>;
  readonly outboxProcessor: ModuleOutboxProcessor;
}

export function registerShipmentsModule(deps: {
  pool: PgPool;
  dbQuery: DbQueryExecutor;
  eventBus: IEventBus;
  subscriptionRegistry: TopicSubscriptionRegistry;
  clock: Clock;
  schemaRegistry: ModuleSchemaRegistry;
  outboxActivityTracker: OutboxActivityTracker;
}): ShipmentsModuleRegistration {
  deps.schemaRegistry.register({
    moduleName: "Shipments",
    schemaName: SHIPMENTS_SCHEMA,
    dbContext: "ShipmentsDbContext",
  });

  const wakeupSignal = new OutboxWakeupSignal();
  const unitOfWork: ShipmentsUnitOfWork = {
    async runInTransaction<T>(work: (repo: ShipmentRepository) => Promise<T>): Promise<T> {
      return runInSchemaTransaction(deps.pool, SHIPMENTS_SCHEMA, async (tx) => {
        const repo = new PgShipmentRepository(SHIPMENTS_SCHEMA, tx, wakeupSignal);
        return work(repo);
      });
    },
  };

  const createShipmentForOrderHandler = createCreateShipmentForOrderCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });
  const startPickingHandler = createStartShipmentPickingCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });
  const markPackedHandler = createMarkShipmentPackedCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });
  const dispatchHandler = createDispatchShipmentCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });
  const confirmDeliveryHandler = createConfirmShipmentDeliveryCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });
  const cancelShipmentByOrderHandler = createCancelShipmentByOrderCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });

  const getShipmentsHandler = createGetShipmentsQueryHandler(deps.dbQuery);
  const getShipmentByIdHandler = createGetShipmentByIdQueryHandler(deps.dbQuery);

  const serializer = createShipmentsOutboxSerializer();

  const domainHandlers: readonly DomainEventHandler[] = [
    createShipmentDispatchedDomainEventHandler({
      eventBus: deps.eventBus,
    }) as DomainEventHandler<ShipmentDispatchedDomainEvent> as DomainEventHandler,
    createShipmentDeliveredDomainEventHandler({
      eventBus: deps.eventBus,
    }) as DomainEventHandler<ShipmentDeliveredDomainEvent> as DomainEventHandler,
  ];

  const outboxProcessor = new ModuleOutboxProcessor({
    pool: deps.pool,
    schemaName: SHIPMENTS_SCHEMA,
    contextName: "ShipmentsDbContext",
    signal: wakeupSignal,
    serializer,
    activityTracker: deps.outboxActivityTracker,
    handlers: domainHandlers,
  });

  registerShipmentsInboxSubscriptions({
    pool: deps.pool,
    schemaName: SHIPMENTS_SCHEMA,
    subscriptionRegistry: deps.subscriptionRegistry,
    createShipmentForOrderHandler,
    cancelShipmentByOrderHandler,
  });

  const router = createShipmentsRouter({
    getShipmentsHandler,
    getShipmentByIdHandler,
    startPickingHandler,
    markPackedHandler,
    dispatchHandler,
    confirmDeliveryHandler,
  });

  return {
    router,
    outboxProcessor,
  };
}
