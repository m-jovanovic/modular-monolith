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
import type { OrderStockReservedIntegrationEvent } from "../../inventory/integration-events/index.js";
import type { OrderCancelledIntegrationEvent } from "../../orders/integration-events/index.js";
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
  createShipmentsOrderCancelledIntegrationEventHandler,
  createShipmentsOrderStockReservedIntegrationEventHandler,
  createStartShipmentPickingCommandHandler,
} from "../application/index.js";
import {
  Shipment,
  type ShipmentDeliveredDomainEvent,
  type ShipmentDispatchedDomainEvent,
  type ShipmentItem,
  type ShipmentRepository,
  type ShipmentStatus,
  type ShipmentsUnitOfWork,
} from "../domain/index.js";
import { createShipmentsRouter } from "../presentation/index.js";

export const SHIPMENTS_SCHEMA = "shipments";

const SHIPMENTS_DOMAIN_DDL = `
CREATE TABLE IF NOT EXISTS shipments.shipments (
    id uuid PRIMARY KEY,
    shipment_number varchar(40) NOT NULL,
    order_id uuid NOT NULL,
    order_number varchar(40) NOT NULL,
    recipient_name varchar(200) NOT NULL,
    shipping_street varchar(250) NOT NULL,
    shipping_city varchar(100) NOT NULL,
    shipping_country varchar(100) NOT NULL,
    shipping_postal_code varchar(30) NOT NULL,
    status varchar(30) NOT NULL,
    carrier varchar(80) NULL,
    tracking_code varchar(80) NULL,
    created_at_utc timestamptz NOT NULL,
    updated_at_utc timestamptz NOT NULL,
    dispatched_at_utc timestamptz NULL,
    delivered_at_utc timestamptz NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_shipments_shipment_number ON shipments.shipments (shipment_number);
CREATE UNIQUE INDEX IF NOT EXISTS ix_shipments_order_id ON shipments.shipments (order_id);
CREATE INDEX IF NOT EXISTS ix_shipments_status ON shipments.shipments (status);

CREATE TABLE IF NOT EXISTS shipments.shipment_items (
    id uuid PRIMARY KEY,
    shipment_id uuid NOT NULL REFERENCES shipments.shipments(id) ON DELETE CASCADE,
    product_id uuid NOT NULL,
    sku varchar(40) NOT NULL,
    product_name varchar(200) NOT NULL,
    quantity integer NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_shipment_items_shipment_id ON shipments.shipment_items (shipment_id);
`;

export async function migrateShipmentsModule(pool: PgPool): Promise<void> {
  await applyModuleSchemaMigration({
    pool,
    schemaName: SHIPMENTS_SCHEMA,
    version: "20261202105313_InitialCreate",
    domainDdlSql: SHIPMENTS_DOMAIN_DDL,
  });
}

class PgShipmentRepository implements ShipmentRepository {
  private readonly tx: SchemaTransactionContext;
  private readonly wakeupSignal: OutboxWakeupSignal;

  public constructor(tx: SchemaTransactionContext, wakeupSignal: OutboxWakeupSignal) {
    this.tx = tx;
    this.wakeupSignal = wakeupSignal;
  }

  public async getById(id: string): Promise<Shipment | null> {
    return this.findOne("WHERE id = $1::uuid FOR UPDATE", [id]);
  }

  public async getByOrderId(orderId: string): Promise<Shipment | null> {
    return this.findOne("WHERE order_id = $1::uuid FOR UPDATE", [orderId]);
  }

  private async findOne(whereClause: string, params: readonly unknown[]): Promise<Shipment | null> {
    const headRes = await this.tx.client.query<{
      id: string;
      shipment_number: string;
      order_id: string;
      order_number: string;
      recipient_name: string;
      shipping_street: string;
      shipping_city: string;
      shipping_country: string;
      shipping_postal_code: string;
      status: ShipmentStatus;
      carrier: string | null;
      tracking_code: string | null;
      created_at_utc: Date | string;
      updated_at_utc: Date | string;
      dispatched_at_utc: Date | string | null;
      delivered_at_utc: Date | string | null;
    }>(
      `SELECT id, shipment_number, order_id, order_number, recipient_name,
              shipping_street, shipping_city, shipping_country, shipping_postal_code,
              status, carrier, tracking_code, created_at_utc, updated_at_utc,
              dispatched_at_utc, delivered_at_utc
       FROM shipments.shipments
       ${whereClause}`,
      [...params],
    );

    const head = headRes.rows[0];
    if (!head) {
      return null;
    }

    const itemRes = await this.tx.client.query<{
      id: string;
      shipment_id: string;
      product_id: string;
      sku: string;
      product_name: string;
      quantity: number | string;
    }>(
      `SELECT id, shipment_id, product_id, sku, product_name, quantity
       FROM shipments.shipment_items
       WHERE shipment_id = $1::uuid
       ORDER BY sku ASC`,
      [head.id],
    );

    const items: ShipmentItem[] = itemRes.rows.map((r) => ({
      id: r.id,
      shipmentId: r.shipment_id,
      productId: r.product_id,
      sku: r.sku,
      productName: r.product_name,
      quantity: Number(r.quantity),
    }));

    return Shipment.rehydrate({
      id: head.id,
      shipmentNumber: head.shipment_number,
      orderId: head.order_id,
      orderNumber: head.order_number,
      recipientName: head.recipient_name,
      shippingStreet: head.shipping_street,
      shippingCity: head.shipping_city,
      shippingCountry: head.shipping_country,
      shippingPostalCode: head.shipping_postal_code,
      status: head.status,
      carrier: head.carrier,
      trackingCode: head.tracking_code,
      createdAtUtc: new Date(head.created_at_utc),
      updatedAtUtc: new Date(head.updated_at_utc),
      dispatchedAtUtc: head.dispatched_at_utc ? new Date(head.dispatched_at_utc) : null,
      deliveredAtUtc: head.delivered_at_utc ? new Date(head.delivered_at_utc) : null,
      items,
    });
  }

  public async insert(shipment: Shipment): Promise<void> {
    await this.tx.client.query(
      `INSERT INTO shipments.shipments (
         id, shipment_number, order_id, order_number, recipient_name,
         shipping_street, shipping_city, shipping_country, shipping_postal_code,
         status, carrier, tracking_code, created_at_utc, updated_at_utc,
         dispatched_at_utc, delivered_at_utc
       ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14, $15, $16)`,
      [
        shipment.id,
        shipment.shipmentNumber,
        shipment.orderId,
        shipment.orderNumber,
        shipment.recipientName,
        shipment.shippingStreet,
        shipment.shippingCity,
        shipment.shippingCountry,
        shipment.shippingPostalCode,
        shipment.status,
        shipment.carrier,
        shipment.trackingCode,
        shipment.createdAtUtc,
        shipment.updatedAtUtc,
        shipment.dispatchedAtUtc,
        shipment.deliveredAtUtc,
      ],
    );

    for (const item of shipment.items) {
      await this.tx.client.query(
        `INSERT INTO shipments.shipment_items (
           id, shipment_id, product_id, sku, product_name, quantity
         ) VALUES ($1, $2, $3, $4, $5, $6)`,
        [item.id, item.shipmentId, item.productId, item.sku, item.productName, item.quantity],
      );
    }

    await insertOutboxMessages(this.tx, SHIPMENTS_SCHEMA, [shipment], this.wakeupSignal);
  }

  public async update(shipment: Shipment): Promise<void> {
    await this.tx.client.query(
      `UPDATE shipments.shipments
       SET status = $2,
           carrier = $3,
           tracking_code = $4,
           updated_at_utc = $5,
           dispatched_at_utc = $6,
           delivered_at_utc = $7
       WHERE id = $1::uuid`,
      [
        shipment.id,
        shipment.status,
        shipment.carrier,
        shipment.trackingCode,
        shipment.updatedAtUtc,
        shipment.dispatchedAtUtc,
        shipment.deliveredAtUtc,
      ],
    );

    await insertOutboxMessages(this.tx, SHIPMENTS_SCHEMA, [shipment], this.wakeupSignal);
  }
}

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
        const repo = new PgShipmentRepository(tx, wakeupSignal);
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

  // Register 2 idempotent Inbox subscriptions
  const stockReservedInbox =
    createIdempotentIntegrationEventHandler<OrderStockReservedIntegrationEvent>({
      pool: deps.pool,
      schemaName: SHIPMENTS_SCHEMA,
      innerHandler: createShipmentsOrderStockReservedIntegrationEventHandler(
        createShipmentForOrderHandler,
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
      schemaName: SHIPMENTS_SCHEMA,
      innerHandler: createShipmentsOrderCancelledIntegrationEventHandler(
        cancelShipmentByOrderHandler,
      ),
    });
  deps.subscriptionRegistry.subscribe<OrderCancelledIntegrationEvent>({
    eventTypeName: "OrderCancelledIntegrationEvent",
    subscriptionName: "shipments.order-cancelled",
    handlerTypeName: orderCancelledInbox.handlerTypeName,
    handlerFactory: () => orderCancelledInbox,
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
