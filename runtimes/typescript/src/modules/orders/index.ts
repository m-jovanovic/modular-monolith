import { OrdersDb } from "./database/orders-db.js";
import { Hono } from "hono";
import type { Clock, DbQueryExecutor, DomainEventHandler, IEventBus } from "../../common/application/index.js";
import type { TopicSubscriptionRegistry } from "../../common/event-bus/index.js";
import { createIdempotentIntegrationEventHandler, ModuleOutboxProcessor, type ModuleSchemaRegistry, type OutboxActivityTracker, OutboxSerializerRegistry, OutboxWakeupSignal, type PgPool } from "../../common/infrastructure/index.js";
import type { OrbitHttpEnv } from "../../common/presentation/index.js";
import type { ICatalogPublicApi } from "../catalog/contracts/index.js";
import { CancelOrderCommandHandler, createOrderCancelledDomainEventHandler, registerCancelOrderEndpoint } from "./features/cancel-order.js";
import { ConfirmOrderStockCommandHandler, createOrdersOrderStockReservedIntegrationEventHandler } from "./features/confirm-order-stock.js";
import { GetOrderByIdQueryHandler, registerGetOrderByIdEndpoint } from "./features/get-order-by-id.js";
import { GetOrdersOverviewQueryHandler, registerGetOrdersOverviewEndpoint } from "./features/get-orders-overview.js";
import { GetOrdersQueryHandler, registerGetOrdersEndpoint } from "./features/get-orders.js";
import { MarkOrderDeliveredCommandHandler, createOrdersShipmentDeliveredIntegrationEventHandler } from "./features/mark-order-delivered.js";
import { MarkOrderShippedCommandHandler, createOrdersShipmentDispatchedIntegrationEventHandler } from "./features/mark-order-shipped.js";
import { createOrderPlacedDomainEventHandler, PlaceOrderCommandHandler, registerPlaceOrderEndpoint } from "./features/place-order.js";
import { createOrdersOrderStockRejectedIntegrationEventHandler, RejectOrderStockCommandHandler } from "./features/reject-order-stock.js";
import { createOrdersUserRegisteredIntegrationEventHandler, UpsertCustomerCommandHandler } from "./features/upsert-customer.js";
import type { OrderCancelledDomainEvent, OrderLineSnapshot, OrderPlacedDomainEvent } from "./domain/index.js";

import { migrateOrdersModule } from "./database/migrations.js";
import { ORDERS_SCHEMA } from "./database/schema.js";

import type { OrderStockRejectedIntegrationEvent, OrderStockReservedIntegrationEvent } from "../inventory/contracts/index.js";
import type { ShipmentDeliveredIntegrationEvent, ShipmentDispatchedIntegrationEvent } from "../shipments/contracts/index.js";
import type { UserProfileUpdatedIntegrationEvent, UserRegisteredIntegrationEvent } from "../users/contracts/index.js";
import { createOrdersUserProfileUpdatedIntegrationEventHandler } from "./features/update-customer-profile.js";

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
  const db = new OrdersDb(deps.pool, wakeupSignal);

  const upsertCustomerHandler = new UpsertCustomerCommandHandler({
    db,
    clock: deps.clock,
  });
  const placeOrderHandler = new PlaceOrderCommandHandler({
    db,
    catalogPublicApi: deps.catalogPublicApi,
    clock: deps.clock,
  });
  const cancelOrderHandler = new CancelOrderCommandHandler({
    db,
    clock: deps.clock,
  });
  const confirmOrderStockHandler = new ConfirmOrderStockCommandHandler({
    db,
    clock: deps.clock,
  });
  const rejectOrderStockHandler = new RejectOrderStockCommandHandler({
    db,
    clock: deps.clock,
  });
  const markOrderShippedHandler = new MarkOrderShippedCommandHandler({
    db,
    clock: deps.clock,
  });
  const markOrderDeliveredHandler = new MarkOrderDeliveredCommandHandler({
    db,
    clock: deps.clock,
  });

  const getOrderByIdHandler = new GetOrderByIdQueryHandler(deps.dbQuery);
  const getOrdersHandler = new GetOrdersQueryHandler(deps.dbQuery);
  const getOrdersOverviewHandler = new GetOrdersOverviewQueryHandler(deps.dbQuery);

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
    db,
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

export function createOrdersOutboxSerializer(): OutboxSerializerRegistry {
  const serializer = new OutboxSerializerRegistry();
  serializer.register("Orders.OrderPlacedDomainEvent", (raw) => ({
    id: String(raw["id"]),
    eventType: "Orders.OrderPlacedDomainEvent",
    occurredOnUtc: new Date(String(raw["occurredOnUtc"])),
    orderId: String(raw["orderId"]),
    orderNumber: String(raw["orderNumber"]),
    customerId: String(raw["customerId"]),
    customerName: String(raw["customerName"]),
    customerEmail: String(raw["customerEmail"]),
    shippingStreet: String(raw["shippingStreet"]),
    shippingCity: String(raw["shippingCity"]),
    shippingCountry: String(raw["shippingCountry"]),
    shippingPostalCode: String(raw["shippingPostalCode"]),
    items: ((raw["items"] as OrderLineSnapshot[] | undefined) ?? []).map((i) => ({
      productId: String(i.productId),
      sku: String(i.sku),
      productName: String(i.productName),
      quantity: Number(i.quantity),
      unitPrice: Number(i.unitPrice),
    })),
  }));
  serializer.register("Orders.OrderCancelledDomainEvent", (raw) => ({
    id: String(raw["id"]),
    eventType: "Orders.OrderCancelledDomainEvent",
    occurredOnUtc: new Date(String(raw["occurredOnUtc"])),
    orderId: String(raw["orderId"]),
    orderNumber: String(raw["orderNumber"]),
    reason: String(raw["reason"]),
  }));
  return serializer;
}

export function registerOrdersInboxSubscriptions(deps: {
  pool: PgPool;
  schemaName: string;
  subscriptionRegistry: TopicSubscriptionRegistry;
  db: OrdersDb;
  upsertCustomerHandler: UpsertCustomerCommandHandler;
  confirmOrderStockHandler: ConfirmOrderStockCommandHandler;
  rejectOrderStockHandler: RejectOrderStockCommandHandler;
  markOrderShippedHandler: MarkOrderShippedCommandHandler;
  markOrderDeliveredHandler: MarkOrderDeliveredCommandHandler;
}): void {
  const userRegisteredInbox = createIdempotentIntegrationEventHandler<UserRegisteredIntegrationEvent>(
    {
      pool: deps.pool,
      schemaName: deps.schemaName,
      subscriptionName: "orders.user-registered",
      innerHandler: createOrdersUserRegisteredIntegrationEventHandler(deps.upsertCustomerHandler),
    },
  );
  deps.subscriptionRegistry.subscribe<UserRegisteredIntegrationEvent>({
    eventTypeName: "UserRegisteredIntegrationEvent",
    subscriptionName: "orders.user-registered",
    handlerTypeName: userRegisteredInbox.handlerTypeName,
    handlerFactory: () => userRegisteredInbox,
  });

  const userProfileUpdatedInbox =
    createIdempotentIntegrationEventHandler<UserProfileUpdatedIntegrationEvent>({
      pool: deps.pool,
      schemaName: deps.schemaName,
      subscriptionName: "orders.user-profile-updated",
      innerHandler: createOrdersUserProfileUpdatedIntegrationEventHandler(deps.db),
    });
  deps.subscriptionRegistry.subscribe<UserProfileUpdatedIntegrationEvent>({
    eventTypeName: "UserProfileUpdatedIntegrationEvent",
    subscriptionName: "orders.user-profile-updated",
    handlerTypeName: userProfileUpdatedInbox.handlerTypeName,
    handlerFactory: () => userProfileUpdatedInbox,
  });

  const stockReservedInbox =
    createIdempotentIntegrationEventHandler<OrderStockReservedIntegrationEvent>({
      pool: deps.pool,
      schemaName: deps.schemaName,
      subscriptionName: "orders.order-stock-reserved",
      innerHandler: createOrdersOrderStockReservedIntegrationEventHandler(
        deps.confirmOrderStockHandler,
      ),
    });
  deps.subscriptionRegistry.subscribe<OrderStockReservedIntegrationEvent>({
    eventTypeName: "OrderStockReservedIntegrationEvent",
    subscriptionName: "orders.order-stock-reserved",
    handlerTypeName: stockReservedInbox.handlerTypeName,
    handlerFactory: () => stockReservedInbox,
  });

  const stockRejectedInbox =
    createIdempotentIntegrationEventHandler<OrderStockRejectedIntegrationEvent>({
      pool: deps.pool,
      schemaName: deps.schemaName,
      subscriptionName: "orders.order-stock-rejected",
      innerHandler: createOrdersOrderStockRejectedIntegrationEventHandler(
        deps.rejectOrderStockHandler,
      ),
    });
  deps.subscriptionRegistry.subscribe<OrderStockRejectedIntegrationEvent>({
    eventTypeName: "OrderStockRejectedIntegrationEvent",
    subscriptionName: "orders.order-stock-rejected",
    handlerTypeName: stockRejectedInbox.handlerTypeName,
    handlerFactory: () => stockRejectedInbox,
  });

  const shipmentDispatchedInbox =
    createIdempotentIntegrationEventHandler<ShipmentDispatchedIntegrationEvent>({
      pool: deps.pool,
      schemaName: deps.schemaName,
      subscriptionName: "orders.shipment-dispatched",
      innerHandler: createOrdersShipmentDispatchedIntegrationEventHandler(
        deps.markOrderShippedHandler,
      ),
    });
  deps.subscriptionRegistry.subscribe<ShipmentDispatchedIntegrationEvent>({
    eventTypeName: "ShipmentDispatchedIntegrationEvent",
    subscriptionName: "orders.shipment-dispatched",
    handlerTypeName: shipmentDispatchedInbox.handlerTypeName,
    handlerFactory: () => shipmentDispatchedInbox,
  });

  const shipmentDeliveredInbox =
    createIdempotentIntegrationEventHandler<ShipmentDeliveredIntegrationEvent>({
      pool: deps.pool,
      schemaName: deps.schemaName,
      subscriptionName: "orders.shipment-delivered",
      innerHandler: createOrdersShipmentDeliveredIntegrationEventHandler(
        deps.markOrderDeliveredHandler,
      ),
    });
  deps.subscriptionRegistry.subscribe<ShipmentDeliveredIntegrationEvent>({
    eventTypeName: "ShipmentDeliveredIntegrationEvent",
    subscriptionName: "orders.shipment-delivered",
    handlerTypeName: shipmentDeliveredInbox.handlerTypeName,
    handlerFactory: () => shipmentDeliveredInbox,
  });
}

export interface OrdersEndpointsDeps {
  readonly placeOrderHandler: PlaceOrderCommandHandler;
  readonly getOrdersHandler: GetOrdersQueryHandler;
  readonly getOrderByIdHandler: GetOrderByIdQueryHandler;
  readonly getOrdersOverviewHandler: GetOrdersOverviewQueryHandler;
  readonly cancelOrderHandler: CancelOrderCommandHandler;
}

export function createOrdersRouter(deps: OrdersEndpointsDeps): Hono<OrbitHttpEnv> {
  const router = new Hono<OrbitHttpEnv>();

  registerPlaceOrderEndpoint(router, deps);
  registerGetOrdersEndpoint(router, deps);
  registerGetOrdersOverviewEndpoint(router, deps);
  registerGetOrderByIdEndpoint(router, deps);
  registerCancelOrderEndpoint(router, deps);

  return router;
}
