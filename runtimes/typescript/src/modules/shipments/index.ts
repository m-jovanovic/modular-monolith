import { ShipmentsDb } from "./database/shipments-db.js";
import { Hono } from "hono";
import type { Clock, DbQueryExecutor, DomainEventHandler, IEventBus } from "../../common/application/index.js";
import type { TopicSubscriptionRegistry } from "../../common/event-bus/index.js";
import { createIdempotentIntegrationEventHandler, ModuleOutboxProcessor, type ModuleSchemaRegistry, type OutboxActivityTracker, OutboxSerializerRegistry, OutboxWakeupSignal, type PgPool } from "../../common/infrastructure/index.js";
import type { OrbitHttpEnv } from "../../common/presentation/index.js";
import { CancelShipmentByOrderCommandHandler, createShipmentsOrderCancelledIntegrationEventHandler } from "./features/cancel-shipment-by-order.js";
import { ConfirmShipmentDeliveryCommandHandler, createShipmentDeliveredDomainEventHandler, registerConfirmShipmentDeliveryEndpoint } from "./features/confirm-shipment-delivery.js";
import { CreateShipmentForOrderCommandHandler, createShipmentsOrderStockReservedIntegrationEventHandler } from "./features/create-shipment-for-order.js";
import { DispatchShipmentCommandHandler, createShipmentDispatchedDomainEventHandler, registerDispatchShipmentEndpoint } from "./features/dispatch-shipment.js";
import { GetShipmentByIdQueryHandler, registerGetShipmentByIdEndpoint } from "./features/get-shipment-by-id.js";
import { GetShipmentsQueryHandler, registerGetShipmentsEndpoint } from "./features/get-shipments.js";
import { MarkShipmentPackedCommandHandler, registerMarkShipmentPackedEndpoint } from "./features/mark-shipment-packed.js";
import { StartShipmentPickingCommandHandler, registerStartShipmentPickingEndpoint } from "./features/start-shipment-picking.js";
import type { ShipmentDeliveredDomainEvent, ShipmentDispatchedDomainEvent } from "./domain/index.js";
import { migrateShipmentsModule } from "./database/migrations.js";
import { SHIPMENTS_SCHEMA } from "./database/schema.js";

import type { OrderStockReservedIntegrationEvent } from "../inventory/contracts/index.js";
import type { OrderCancelledIntegrationEvent } from "../orders/contracts/index.js";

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
  const db = new ShipmentsDb(deps.pool, wakeupSignal);

  const createShipmentForOrderHandler = new CreateShipmentForOrderCommandHandler({
    db,
    clock: deps.clock,
  });
  const startPickingHandler = new StartShipmentPickingCommandHandler({
    db,
    clock: deps.clock,
  });
  const markPackedHandler = new MarkShipmentPackedCommandHandler({
    db,
    clock: deps.clock,
  });
  const dispatchHandler = new DispatchShipmentCommandHandler({
    db,
    clock: deps.clock,
  });
  const confirmDeliveryHandler = new ConfirmShipmentDeliveryCommandHandler({
    db,
    clock: deps.clock,
  });
  const cancelShipmentByOrderHandler = new CancelShipmentByOrderCommandHandler({
    db,
    clock: deps.clock,
  });

  const getShipmentsHandler = new GetShipmentsQueryHandler(deps.dbQuery);
  const getShipmentByIdHandler = new GetShipmentByIdQueryHandler(deps.dbQuery);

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

export function createShipmentsOutboxSerializer(): OutboxSerializerRegistry {
  const serializer = new OutboxSerializerRegistry();
  serializer.register("Shipments.ShipmentDispatchedDomainEvent", (raw) => ({
    id: String(raw["id"]),
    eventType: "Shipments.ShipmentDispatchedDomainEvent",
    occurredOnUtc: new Date(String(raw["occurredOnUtc"])),
    shipmentId: String(raw["shipmentId"]),
    shipmentNumber: String(raw["shipmentNumber"]),
    orderId: String(raw["orderId"]),
    carrier: String(raw["carrier"]),
    trackingCode: String(raw["trackingCode"]),
  }));
  serializer.register("Shipments.ShipmentDeliveredDomainEvent", (raw) => ({
    id: String(raw["id"]),
    eventType: "Shipments.ShipmentDeliveredDomainEvent",
    occurredOnUtc: new Date(String(raw["occurredOnUtc"])),
    shipmentId: String(raw["shipmentId"]),
    shipmentNumber: String(raw["shipmentNumber"]),
    orderId: String(raw["orderId"]),
    deliveredAtUtc: new Date(String(raw["deliveredAtUtc"])),
  }));
  return serializer;
}

export function registerShipmentsInboxSubscriptions(deps: {
  pool: PgPool;
  schemaName: string;
  subscriptionRegistry: TopicSubscriptionRegistry;
  createShipmentForOrderHandler: CreateShipmentForOrderCommandHandler;
  cancelShipmentByOrderHandler: CancelShipmentByOrderCommandHandler;
}): void {
  const stockReservedInbox =
    createIdempotentIntegrationEventHandler<OrderStockReservedIntegrationEvent>({
      pool: deps.pool,
      schemaName: deps.schemaName,
      subscriptionName: "shipments.order-stock-reserved",
      innerHandler: createShipmentsOrderStockReservedIntegrationEventHandler(
        deps.createShipmentForOrderHandler,
      ),
    });
  deps.subscriptionRegistry.subscribe<OrderStockReservedIntegrationEvent>({
    eventTypeName: "OrderStockReservedIntegrationEvent",
    subscriptionName: "shipments.order-stock-reserved",
    handlerTypeName: stockReservedInbox.handlerTypeName,
    handlerFactory: () => stockReservedInbox,
  });

  const orderCancelledInbox =
    createIdempotentIntegrationEventHandler<OrderCancelledIntegrationEvent>({
      pool: deps.pool,
      schemaName: deps.schemaName,
      subscriptionName: "shipments.order-cancelled",
      innerHandler: createShipmentsOrderCancelledIntegrationEventHandler(
        deps.cancelShipmentByOrderHandler,
      ),
    });
  deps.subscriptionRegistry.subscribe<OrderCancelledIntegrationEvent>({
    eventTypeName: "OrderCancelledIntegrationEvent",
    subscriptionName: "shipments.order-cancelled",
    handlerTypeName: orderCancelledInbox.handlerTypeName,
    handlerFactory: () => orderCancelledInbox,
  });
}

export interface ShipmentsEndpointsDeps {
  readonly getShipmentsHandler: GetShipmentsQueryHandler;
  readonly getShipmentByIdHandler: GetShipmentByIdQueryHandler;
  readonly startPickingHandler: StartShipmentPickingCommandHandler;
  readonly markPackedHandler: MarkShipmentPackedCommandHandler;
  readonly dispatchHandler: DispatchShipmentCommandHandler;
  readonly confirmDeliveryHandler: ConfirmShipmentDeliveryCommandHandler;
}

export function createShipmentsRouter(deps: ShipmentsEndpointsDeps): Hono<OrbitHttpEnv> {
  const router = new Hono<OrbitHttpEnv>();

  registerGetShipmentsEndpoint(router, deps);
  registerGetShipmentByIdEndpoint(router, deps);
  registerStartShipmentPickingEndpoint(router, deps);
  registerMarkShipmentPackedEndpoint(router, deps);
  registerDispatchShipmentEndpoint(router, deps);
  registerConfirmShipmentDeliveryEndpoint(router, deps);

  return router;
}
