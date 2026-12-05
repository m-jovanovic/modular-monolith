import { InventoryDb } from "./database/inventory-db.js";
import { Hono } from "hono";
import type { Clock, DbQueryExecutor, DomainEventHandler, IEventBus } from "../../common/application/index.js";
import type { TopicSubscriptionRegistry } from "../../common/event-bus/index.js";
import { createIdempotentIntegrationEventHandler, ModuleOutboxProcessor, type ModuleSchemaRegistry, type OutboxActivityTracker, OutboxSerializerRegistry, OutboxWakeupSignal, type PgPool } from "../../common/infrastructure/index.js";
import type { OrbitHttpEnv } from "../../common/presentation/index.js";
import { AdjustStockCommandHandler, createLowStockDetectedDomainEventHandler, registerAdjustStockEndpoint } from "./features/adjust-stock.js";
import { CreatePurchaseOrderCommandHandler, registerCreatePurchaseOrderEndpoint } from "./features/create-purchase-order.js";
import { ReceivePurchaseOrderCommandHandler, registerReceivePurchaseOrderEndpoint } from "./features/receive-purchase-order.js";
import { CancelPurchaseOrderCommandHandler, registerCancelPurchaseOrderEndpoint } from "./features/cancel-purchase-order.js";
import { GetPurchaseOrdersQueryHandler, registerGetPurchaseOrdersEndpoint } from "./features/get-purchase-orders.js";
import { CommitDispatchedStockCommandHandler, createInventoryShipmentDispatchedIntegrationEventHandler } from "./features/commit-dispatched-stock.js";
import { GetStockByProductQueryHandler, registerGetStockByProductEndpoint } from "./features/get-stock-by-product.js";
import { GetStockItemsQueryHandler, registerGetStockItemsEndpoint } from "./features/get-stock-items.js";
import { GetStockMovementsQueryHandler, registerGetStockMovementsEndpoint } from "./features/get-stock-movements.js";
import { MarkStockDiscontinuedCommandHandler, createProductDiscontinuedIntegrationEventHandler } from "./features/mark-stock-discontinued.js";
import { createOrderPlacedIntegrationEventHandler, createOrderStockRejectedDomainEventHandler, createOrderStockReservedDomainEventHandler, ReserveOrderStockCommandHandler } from "./features/reserve-order-stock.js";
import { createProductPublishedIntegrationEventHandler, ProvisionStockItemCommandHandler } from "./features/provision-stock-item.js";
import { createInventoryOrderCancelledIntegrationEventHandler, ReleaseOrderStockCommandHandler } from "./features/release-order-stock.js";
import { RestockItemCommandHandler, registerRestockItemEndpoint } from "./features/restock-item.js";
import type { LowStockDetectedDomainEvent, OrderStockRejectedDomainEvent, OrderStockReservedDomainEvent, ReservedLineSnapshot } from "./domain/index.js";
import { migrateInventoryModule } from "./database/migrations.js";
import { INVENTORY_SCHEMA } from "./database/schema.js";


import type { ProductDiscontinuedIntegrationEvent, ProductPublishedIntegrationEvent } from "../catalog/contracts/index.js";
import type { OrderCancelledIntegrationEvent, OrderPlacedIntegrationEvent } from "../orders/contracts/index.js";
import type { ShipmentDispatchedIntegrationEvent } from "../shipments/contracts/index.js";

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
  const db = new InventoryDb(deps.pool, wakeupSignal);

  const provisionStockItemHandler = new ProvisionStockItemCommandHandler({
    db,
    clock: deps.clock,
  });
  const restockItemHandler = new RestockItemCommandHandler({
    db,
    clock: deps.clock,
  });
  const adjustStockHandler = new AdjustStockCommandHandler({
    db,
    clock: deps.clock,
  });
  const reserveOrderStockHandler = new ReserveOrderStockCommandHandler({
    db,
    clock: deps.clock,
  });
  const releaseOrderStockHandler = new ReleaseOrderStockCommandHandler({
    db,
    clock: deps.clock,
  });
  const commitDispatchedStockHandler = new CommitDispatchedStockCommandHandler({
    db,
    clock: deps.clock,
  });
  const markStockDiscontinuedHandler = new MarkStockDiscontinuedCommandHandler({
    db,
    clock: deps.clock,
  });

  const getStockItemsHandler = new GetStockItemsQueryHandler(deps.dbQuery);
  const getStockByProductHandler = new GetStockByProductQueryHandler(deps.dbQuery);
  const getStockMovementsHandler = new GetStockMovementsQueryHandler(deps.dbQuery);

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
    createPurchaseOrderHandler: new CreatePurchaseOrderCommandHandler({ db, clock: deps.clock }),
    receivePurchaseOrderHandler: new ReceivePurchaseOrderCommandHandler({ db, clock: deps.clock }),
    cancelPurchaseOrderHandler: new CancelPurchaseOrderCommandHandler({ db, clock: deps.clock }),
    getPurchaseOrdersHandler: new GetPurchaseOrdersQueryHandler(deps.dbQuery),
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

export function createInventoryOutboxSerializer(): OutboxSerializerRegistry {
  const serializer = new OutboxSerializerRegistry();
  serializer.register("Inventory.OrderStockReservedDomainEvent", (raw) => ({
    id: String(raw["id"]),
    eventType: "Inventory.OrderStockReservedDomainEvent",
    occurredOnUtc: new Date(String(raw["occurredOnUtc"])),
    customerId: typeof raw["customerId"] === "string" ? raw["customerId"] : null,
    orderId: String(raw["orderId"]),
    orderNumber: String(raw["orderNumber"]),
    recipientName: String(raw["recipientName"]),
    shippingStreet: String(raw["shippingStreet"]),
    shippingCity: String(raw["shippingCity"]),
    shippingCountry: String(raw["shippingCountry"]),
    shippingPostalCode: String(raw["shippingPostalCode"]),
    reservedItems: ((raw["reservedItems"] as ReservedLineSnapshot[] | undefined) ?? []).map(
      (i) => ({
        productId: String(i.productId),
        sku: String(i.sku),
        productName: String(i.productName),
        quantity: Number(i.quantity),
      }),
    ),
  }));
  serializer.register("Inventory.OrderStockRejectedDomainEvent", (raw) => ({
    id: String(raw["id"]),
    eventType: "Inventory.OrderStockRejectedDomainEvent",
    occurredOnUtc: new Date(String(raw["occurredOnUtc"])),
    orderId: String(raw["orderId"]),
    orderNumber: String(raw["orderNumber"]),
    reason: String(raw["reason"]),
  }));
  serializer.register("Inventory.LowStockDetectedDomainEvent", (raw) => ({
    id: String(raw["id"]),
    eventType: "Inventory.LowStockDetectedDomainEvent",
    occurredOnUtc: new Date(String(raw["occurredOnUtc"])),
    productId: String(raw["productId"]),
    sku: String(raw["sku"]),
    productName: String(raw["productName"]),
    availableQuantity: Number(raw["availableQuantity"]),
    reorderThreshold: Number(raw["reorderThreshold"]),
  }));
  return serializer;
}

export function registerInventoryInboxSubscriptions(deps: {
  pool: PgPool;
  schemaName: string;
  subscriptionRegistry: TopicSubscriptionRegistry;
  provisionStockItemHandler: ProvisionStockItemCommandHandler;
  markStockDiscontinuedHandler: MarkStockDiscontinuedCommandHandler;
  reserveOrderStockHandler: ReserveOrderStockCommandHandler;
  releaseOrderStockHandler: ReleaseOrderStockCommandHandler;
  commitDispatchedStockHandler: CommitDispatchedStockCommandHandler;
}): void {
  const productPublishedInbox =
    createIdempotentIntegrationEventHandler<ProductPublishedIntegrationEvent>({
      pool: deps.pool,
      schemaName: deps.schemaName,
      subscriptionName: "inventory.product-published",
      innerHandler: createProductPublishedIntegrationEventHandler(deps.provisionStockItemHandler),
    });
  deps.subscriptionRegistry.subscribe<ProductPublishedIntegrationEvent>({
    eventTypeName: "ProductPublishedIntegrationEvent",
    subscriptionName: "inventory.product-published",
    handlerTypeName: productPublishedInbox.handlerTypeName,
    handlerFactory: () => productPublishedInbox,
  });

  const productDiscontinuedInbox =
    createIdempotentIntegrationEventHandler<ProductDiscontinuedIntegrationEvent>({
      pool: deps.pool,
      schemaName: deps.schemaName,
      subscriptionName: "inventory.product-discontinued",
      innerHandler: createProductDiscontinuedIntegrationEventHandler(
        deps.markStockDiscontinuedHandler,
      ),
    });
  deps.subscriptionRegistry.subscribe<ProductDiscontinuedIntegrationEvent>({
    eventTypeName: "ProductDiscontinuedIntegrationEvent",
    subscriptionName: "inventory.product-discontinued",
    handlerTypeName: productDiscontinuedInbox.handlerTypeName,
    handlerFactory: () => productDiscontinuedInbox,
  });

  const orderPlacedInbox = createIdempotentIntegrationEventHandler<OrderPlacedIntegrationEvent>({
    pool: deps.pool,
    schemaName: deps.schemaName,
    subscriptionName: "inventory.order-placed",
    innerHandler: createOrderPlacedIntegrationEventHandler(deps.reserveOrderStockHandler),
  });
  deps.subscriptionRegistry.subscribe<OrderPlacedIntegrationEvent>({
    eventTypeName: "OrderPlacedIntegrationEvent",
    subscriptionName: "inventory.order-placed",
    handlerTypeName: orderPlacedInbox.handlerTypeName,
    handlerFactory: () => orderPlacedInbox,
  });

  const orderCancelledInbox =
    createIdempotentIntegrationEventHandler<OrderCancelledIntegrationEvent>({
      pool: deps.pool,
      schemaName: deps.schemaName,
      subscriptionName: "inventory.order-cancelled",
      innerHandler: createInventoryOrderCancelledIntegrationEventHandler(
        deps.releaseOrderStockHandler,
      ),
    });
  deps.subscriptionRegistry.subscribe<OrderCancelledIntegrationEvent>({
    eventTypeName: "OrderCancelledIntegrationEvent",
    subscriptionName: "inventory.order-cancelled",
    handlerTypeName: orderCancelledInbox.handlerTypeName,
    handlerFactory: () => orderCancelledInbox,
  });

  const shipmentDispatchedInbox =
    createIdempotentIntegrationEventHandler<ShipmentDispatchedIntegrationEvent>({
      pool: deps.pool,
      schemaName: deps.schemaName,
      subscriptionName: "inventory.shipment-dispatched",
      innerHandler: createInventoryShipmentDispatchedIntegrationEventHandler(
        deps.commitDispatchedStockHandler,
      ),
    });
  deps.subscriptionRegistry.subscribe<ShipmentDispatchedIntegrationEvent>({
    eventTypeName: "ShipmentDispatchedIntegrationEvent",
    subscriptionName: "inventory.shipment-dispatched",
    handlerTypeName: shipmentDispatchedInbox.handlerTypeName,
    handlerFactory: () => shipmentDispatchedInbox,
  });
}

export interface InventoryEndpointsDeps {
  readonly createPurchaseOrderHandler: CreatePurchaseOrderCommandHandler;
  readonly receivePurchaseOrderHandler: ReceivePurchaseOrderCommandHandler;
  readonly cancelPurchaseOrderHandler: CancelPurchaseOrderCommandHandler;
  readonly getPurchaseOrdersHandler: GetPurchaseOrdersQueryHandler;
  readonly getStockItemsHandler: GetStockItemsQueryHandler;
  readonly getStockByProductHandler: GetStockByProductQueryHandler;
  readonly restockItemHandler: RestockItemCommandHandler;
  readonly adjustStockHandler: AdjustStockCommandHandler;
  readonly getStockMovementsHandler: GetStockMovementsQueryHandler;
}

export function createInventoryRouter(deps: InventoryEndpointsDeps): Hono<OrbitHttpEnv> {
  const router = new Hono<OrbitHttpEnv>();

  registerCreatePurchaseOrderEndpoint(router, deps.createPurchaseOrderHandler);
  registerReceivePurchaseOrderEndpoint(router, deps.receivePurchaseOrderHandler);
  registerCancelPurchaseOrderEndpoint(router, deps.cancelPurchaseOrderHandler);
  registerGetPurchaseOrdersEndpoint(router, deps.getPurchaseOrdersHandler);

  registerGetStockItemsEndpoint(router, deps);
  registerGetStockByProductEndpoint(router, deps);
  registerRestockItemEndpoint(router, deps);
  registerAdjustStockEndpoint(router, deps);
  registerGetStockMovementsEndpoint(router, deps);

  return router;
}
