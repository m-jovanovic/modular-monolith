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
  OutboxSerializerRegistry,
  OutboxWakeupSignal,
  type PgPool,
  type SchemaTransactionContext,
  applyModuleSchemaMigration,
  createIdempotentIntegrationEventHandler,
  insertOutboxMessages,
  runInSchemaTransaction,
} from "../../../common/infrastructure/index.js";
import type { OrbitHttpEnv } from "../../../common/presentation/index.js";
import type { ICatalogPublicApi } from "../../catalog/public-api/index.js";
import type {
  OrderStockRejectedIntegrationEvent,
  OrderStockReservedIntegrationEvent,
} from "../../inventory/integration-events/index.js";
import type {
  ShipmentDeliveredIntegrationEvent,
  ShipmentDispatchedIntegrationEvent,
} from "../../shipments/integration-events/index.js";
import type {
  UserProfileUpdatedIntegrationEvent,
  UserRegisteredIntegrationEvent,
} from "../../users/integration-events/index.js";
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
  createOrdersOrderStockRejectedIntegrationEventHandler,
  createOrdersOrderStockReservedIntegrationEventHandler,
  createOrdersShipmentDeliveredIntegrationEventHandler,
  createOrdersShipmentDispatchedIntegrationEventHandler,
  createOrdersUserProfileUpdatedIntegrationEventHandler,
  createOrdersUserRegisteredIntegrationEventHandler,
  createPlaceOrderCommandHandler,
  createRejectOrderStockCommandHandler,
  createUpsertCustomerCommandHandler,
} from "../application/index.js";
import {
  Customer,
  type CustomerRepository,
  Order,
  type OrderCancelledDomainEvent,
  type OrderItem,
  type OrderLineSnapshot,
  type OrderPlacedDomainEvent,
  type OrderRepository,
  type OrderStatus,
  type OrdersUnitOfWork,
} from "../domain/index.js";
import { createOrdersRouter } from "../presentation/index.js";

export const ORDERS_SCHEMA = "orders";

const ORDERS_DOMAIN_DDL = `
CREATE TABLE IF NOT EXISTS orders.customers (
    id uuid PRIMARY KEY,
    email varchar(256) NOT NULL,
    first_name varchar(100) NOT NULL,
    last_name varchar(100) NOT NULL,
    created_at_utc timestamptz NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_customers_email ON orders.customers (email);

CREATE TABLE IF NOT EXISTS orders.orders (
    id uuid PRIMARY KEY,
    order_number varchar(40) NOT NULL,
    customer_id uuid NOT NULL,
    customer_name varchar(200) NOT NULL,
    customer_email varchar(256) NOT NULL,
    shipping_street varchar(250) NOT NULL,
    shipping_city varchar(100) NOT NULL,
    shipping_country varchar(100) NOT NULL,
    shipping_postal_code varchar(30) NOT NULL,
    currency varchar(3) NOT NULL,
    total_amount numeric(18,2) NOT NULL,
    status varchar(30) NOT NULL,
    carrier varchar(80) NULL,
    tracking_code varchar(80) NULL,
    rejection_reason varchar(1000) NULL,
    cancellation_reason varchar(500) NULL,
    created_at_utc timestamptz NOT NULL,
    updated_at_utc timestamptz NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_orders_order_number ON orders.orders (order_number);
CREATE INDEX IF NOT EXISTS ix_orders_customer_id_created_at_utc ON orders.orders (customer_id, created_at_utc);
CREATE INDEX IF NOT EXISTS ix_orders_status ON orders.orders (status);

CREATE TABLE IF NOT EXISTS orders.order_items (
    id uuid PRIMARY KEY,
    order_id uuid NOT NULL REFERENCES orders.orders(id) ON DELETE CASCADE,
    product_id uuid NOT NULL,
    sku varchar(40) NOT NULL,
    product_name varchar(200) NOT NULL,
    quantity integer NOT NULL,
    unit_price numeric(18,2) NOT NULL,
    line_total numeric(18,2) NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_order_items_order_id ON orders.order_items (order_id);
`;

export async function migrateOrdersModule(pool: PgPool): Promise<void> {
  await applyModuleSchemaMigration({
    pool,
    schemaName: ORDERS_SCHEMA,
    version: "20261202105303_InitialCreate",
    domainDdlSql: ORDERS_DOMAIN_DDL,
  });
}

class PgCustomerRepository implements CustomerRepository {
  private readonly tx: SchemaTransactionContext;

  public constructor(tx: SchemaTransactionContext) {
    this.tx = tx;
  }

  public async getById(id: string): Promise<Customer | null> {
    const res = await this.tx.client.query<{
      id: string;
      email: string;
      first_name: string;
      last_name: string;
      created_at_utc: Date | string;
    }>(
      `SELECT id, email, first_name, last_name, created_at_utc
       FROM orders.customers
       WHERE id = $1::uuid`,
      [id],
    );
    const row = res.rows[0];
    if (!row) {
      return null;
    }
    return Customer.rehydrate({
      id: row.id,
      email: row.email,
      firstName: row.first_name,
      lastName: row.last_name,
      createdAtUtc: new Date(row.created_at_utc),
    });
  }

  public async insert(customer: Customer): Promise<void> {
    await this.tx.client.query(
      `INSERT INTO orders.customers (id, email, first_name, last_name, created_at_utc)
       VALUES ($1, $2, $3, $4, $5)
       ON CONFLICT (id) DO NOTHING`,
      [customer.id, customer.email, customer.firstName, customer.lastName, customer.createdAtUtc],
    );
  }

  public async update(customer: Customer): Promise<void> {
    await this.tx.client.query(
      `UPDATE orders.customers
       SET email = $2,
           first_name = $3,
           last_name = $4
       WHERE id = $1::uuid`,
      [customer.id, customer.email, customer.firstName, customer.lastName],
    );
  }
}

class PgOrderRepository implements OrderRepository {
  private readonly tx: SchemaTransactionContext;
  private readonly wakeupSignal: OutboxWakeupSignal;

  public constructor(tx: SchemaTransactionContext, wakeupSignal: OutboxWakeupSignal) {
    this.tx = tx;
    this.wakeupSignal = wakeupSignal;
  }

  public async getById(id: string): Promise<Order | null> {
    const headRes = await this.tx.client.query<{
      id: string;
      order_number: string;
      customer_id: string;
      customer_name: string;
      customer_email: string;
      shipping_street: string;
      shipping_city: string;
      shipping_country: string;
      shipping_postal_code: string;
      currency: string;
      total_amount: string | number;
      status: OrderStatus;
      carrier: string | null;
      tracking_code: string | null;
      rejection_reason: string | null;
      cancellation_reason: string | null;
      created_at_utc: Date | string;
      updated_at_utc: Date | string;
    }>(
      `SELECT id, order_number, customer_id, customer_name, customer_email,
              shipping_street, shipping_city, shipping_country, shipping_postal_code,
              currency, total_amount, status, carrier, tracking_code,
              rejection_reason, cancellation_reason, created_at_utc, updated_at_utc
       FROM orders.orders
       WHERE id = $1::uuid
       FOR UPDATE`,
      [id],
    );
    const head = headRes.rows[0];
    if (!head) {
      return null;
    }

    const itemRes = await this.tx.client.query<{
      id: string;
      order_id: string;
      product_id: string;
      sku: string;
      product_name: string;
      quantity: number | string;
      unit_price: string | number;
      line_total: string | number;
    }>(
      `SELECT id, order_id, product_id, sku, product_name, quantity, unit_price, line_total
       FROM orders.order_items
       WHERE order_id = $1::uuid
       ORDER BY sku ASC`,
      [id],
    );

    const items: OrderItem[] = itemRes.rows.map((r) => ({
      id: r.id,
      orderId: r.order_id,
      productId: r.product_id,
      sku: r.sku,
      productName: r.product_name,
      quantity: Number(r.quantity),
      unitPrice: Number(r.unit_price),
      lineTotal: Number(r.line_total),
    }));

    return Order.rehydrate({
      id: head.id,
      orderNumber: head.order_number,
      customerId: head.customer_id,
      customerName: head.customer_name,
      customerEmail: head.customer_email,
      shippingStreet: head.shipping_street,
      shippingCity: head.shipping_city,
      shippingCountry: head.shipping_country,
      shippingPostalCode: head.shipping_postal_code,
      currency: head.currency,
      totalAmount: Number(head.total_amount),
      status: head.status,
      carrier: head.carrier,
      trackingCode: head.tracking_code,
      rejectionReason: head.rejection_reason,
      cancellationReason: head.cancellation_reason,
      createdAtUtc: new Date(head.created_at_utc),
      updatedAtUtc: new Date(head.updated_at_utc),
      items,
    });
  }

  public async insert(order: Order): Promise<void> {
    await this.tx.client.query(
      `INSERT INTO orders.orders (
         id, order_number, customer_id, customer_name, customer_email,
         shipping_street, shipping_city, shipping_country, shipping_postal_code,
         currency, total_amount, status, carrier, tracking_code,
         rejection_reason, cancellation_reason, created_at_utc, updated_at_utc
       ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14, $15, $16, $17, $18)`,
      [
        order.id,
        order.orderNumber,
        order.customerId,
        order.customerName,
        order.customerEmail,
        order.shippingStreet,
        order.shippingCity,
        order.shippingCountry,
        order.shippingPostalCode,
        order.currency,
        order.totalAmount,
        order.status,
        order.carrier,
        order.trackingCode,
        order.rejectionReason,
        order.cancellationReason,
        order.createdAtUtc,
        order.updatedAtUtc,
      ],
    );

    for (const item of order.items) {
      await this.tx.client.query(
        `INSERT INTO orders.order_items (
           id, order_id, product_id, sku, product_name, quantity, unit_price, line_total
         ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8)`,
        [
          item.id,
          item.orderId,
          item.productId,
          item.sku,
          item.productName,
          item.quantity,
          item.unitPrice,
          item.lineTotal,
        ],
      );
    }

    await insertOutboxMessages(this.tx, ORDERS_SCHEMA, [order], this.wakeupSignal);
  }

  public async update(order: Order): Promise<void> {
    await this.tx.client.query(
      `UPDATE orders.orders
       SET status = $2,
           carrier = $3,
           tracking_code = $4,
           rejection_reason = $5,
           cancellation_reason = $6,
           updated_at_utc = $7
       WHERE id = $1::uuid`,
      [
        order.id,
        order.status,
        order.carrier,
        order.trackingCode,
        order.rejectionReason,
        order.cancellationReason,
        order.updatedAtUtc,
      ],
    );

    await insertOutboxMessages(this.tx, ORDERS_SCHEMA, [order], this.wakeupSignal);
  }
}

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
        const orders = new PgOrderRepository(tx, wakeupSignal);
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

  // Register 6 idempotent Inbox subscriptions
  const userRegisteredInbox = createIdempotentIntegrationEventHandler<UserRegisteredIntegrationEvent>(
    {
      pool: deps.pool,
      schemaName: ORDERS_SCHEMA,
      innerHandler: createOrdersUserRegisteredIntegrationEventHandler(upsertCustomerHandler),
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
      schemaName: ORDERS_SCHEMA,
      innerHandler: createOrdersUserProfileUpdatedIntegrationEventHandler(unitOfWork),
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
      schemaName: ORDERS_SCHEMA,
      innerHandler: createOrdersOrderStockReservedIntegrationEventHandler(confirmOrderStockHandler),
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
      schemaName: ORDERS_SCHEMA,
      innerHandler: createOrdersOrderStockRejectedIntegrationEventHandler(rejectOrderStockHandler),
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
      schemaName: ORDERS_SCHEMA,
      innerHandler: createOrdersShipmentDispatchedIntegrationEventHandler(markOrderShippedHandler),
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
      schemaName: ORDERS_SCHEMA,
      innerHandler: createOrdersShipmentDeliveredIntegrationEventHandler(markOrderDeliveredHandler),
    });
  deps.subscriptionRegistry.subscribe<ShipmentDeliveredIntegrationEvent>({
    eventTypeName: "ShipmentDeliveredIntegrationEvent",
    subscriptionName: "orders.shipment-delivered",
    handlerTypeName: shipmentDeliveredInbox.handlerTypeName,
    handlerFactory: () => shipmentDeliveredInbox,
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
