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
import type {
  ProductDiscontinuedIntegrationEvent,
  ProductPublishedIntegrationEvent,
} from "../../catalog/integration-events/index.js";
import type {
  OrderCancelledIntegrationEvent,
  OrderPlacedIntegrationEvent,
} from "../../orders/integration-events/index.js";
import type { ShipmentDispatchedIntegrationEvent } from "../../shipments/integration-events/index.js";
import {
  createAdjustStockCommandHandler,
  createCommitDispatchedStockCommandHandler,
  createGetStockByProductQueryHandler,
  createGetStockItemsQueryHandler,
  createGetStockMovementsQueryHandler,
  createInventoryOrderCancelledIntegrationEventHandler,
  createInventoryShipmentDispatchedIntegrationEventHandler,
  createLowStockDetectedDomainEventHandler,
  createMarkStockDiscontinuedCommandHandler,
  createOrderPlacedIntegrationEventHandler,
  createOrderStockRejectedDomainEventHandler,
  createOrderStockReservedDomainEventHandler,
  createProductDiscontinuedIntegrationEventHandler,
  createProductPublishedIntegrationEventHandler,
  createProvisionStockItemCommandHandler,
  createReleaseOrderStockCommandHandler,
  createReserveOrderStockCommandHandler,
  createRestockItemCommandHandler,
} from "../application/index.js";
import {
  type InventoryUnitOfWork,
  type LowStockDetectedDomainEvent,
  type OrderStockRejectedDomainEvent,
  type OrderStockReservedDomainEvent,
  type ReservationStatus,
  type ReservedLineSnapshot,
  StockItem,
  type StockMovement,
  type StockRepository,
  StockReservation,
  type StockReservationLine,
} from "../domain/index.js";
import { createInventoryRouter } from "../presentation/index.js";

export const INVENTORY_SCHEMA = "inventory";

const INVENTORY_DOMAIN_DDL = `
CREATE TABLE IF NOT EXISTS inventory.stock_items (
    id uuid PRIMARY KEY,
    product_id uuid NOT NULL,
    sku varchar(40) NOT NULL,
    product_name varchar(200) NOT NULL,
    quantity_on_hand integer NOT NULL,
    quantity_reserved integer NOT NULL,
    reorder_threshold integer NOT NULL,
    is_discontinued boolean NOT NULL,
    updated_at_utc timestamptz NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_stock_items_product_id ON inventory.stock_items (product_id);
CREATE UNIQUE INDEX IF NOT EXISTS ix_stock_items_sku ON inventory.stock_items (sku);

CREATE TABLE IF NOT EXISTS inventory.stock_movements (
    id uuid PRIMARY KEY,
    stock_item_id uuid NOT NULL,
    product_id uuid NOT NULL,
    sku varchar(40) NOT NULL,
    movement_type varchar(30) NOT NULL,
    quantity_delta integer NOT NULL,
    reference varchar(250) NOT NULL,
    occurred_at_utc timestamptz NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_stock_movements_product_id_occurred_at_utc
    ON inventory.stock_movements (product_id, occurred_at_utc);

CREATE TABLE IF NOT EXISTS inventory.stock_reservations (
    id uuid PRIMARY KEY,
    order_id uuid NOT NULL,
    order_number varchar(40) NOT NULL,
    recipient_name varchar(200) NOT NULL,
    shipping_street varchar(250) NOT NULL,
    shipping_city varchar(100) NOT NULL,
    shipping_country varchar(100) NOT NULL,
    shipping_postal_code varchar(30) NOT NULL,
    status varchar(30) NOT NULL,
    rejection_reason varchar(1000) NULL,
    created_at_utc timestamptz NOT NULL,
    updated_at_utc timestamptz NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_stock_reservations_order_id ON inventory.stock_reservations (order_id);

CREATE TABLE IF NOT EXISTS inventory.stock_reservation_lines (
    id uuid PRIMARY KEY,
    stock_reservation_id uuid NOT NULL REFERENCES inventory.stock_reservations(id) ON DELETE CASCADE,
    product_id uuid NOT NULL,
    sku varchar(40) NOT NULL,
    product_name varchar(200) NOT NULL,
    quantity integer NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_stock_reservation_lines_stock_reservation_id
    ON inventory.stock_reservation_lines (stock_reservation_id);
`;

export async function migrateInventoryModule(pool: PgPool): Promise<void> {
  await applyModuleSchemaMigration({
    pool,
    schemaName: INVENTORY_SCHEMA,
    version: "20261202105254_InitialCreate",
    domainDdlSql: INVENTORY_DOMAIN_DDL,
  });
}

interface StockItemDbRow {
  id: string;
  product_id: string;
  sku: string;
  product_name: string;
  quantity_on_hand: number | string;
  quantity_reserved: number | string;
  reorder_threshold: number | string;
  is_discontinued: boolean;
  updated_at_utc: Date | string;
  xmin?: string;
}

class PgStockRepository implements StockRepository {
  private readonly tx: SchemaTransactionContext;
  private readonly wakeupSignal: OutboxWakeupSignal;

  public constructor(tx: SchemaTransactionContext, wakeupSignal: OutboxWakeupSignal) {
    this.tx = tx;
    this.wakeupSignal = wakeupSignal;
  }

  public async getByProductId(productId: string): Promise<StockItem | null> {
    const res = await this.tx.client.query<StockItemDbRow>(
      `SELECT id, product_id, sku, product_name, quantity_on_hand, quantity_reserved,
              reorder_threshold, is_discontinued, updated_at_utc, xmin::text AS xmin
       FROM inventory.stock_items
       WHERE product_id = $1::uuid`,
      [productId],
    );
    const row = res.rows[0];
    if (!row) {
      return null;
    }
    return this.mapStockItem(row);
  }

  public async getByProductIdsForUpdate(
    productIds: readonly string[],
  ): Promise<ReadonlyMap<string, StockItem>> {
    if (productIds.length === 0) {
      return new Map();
    }
    const orderedIds = Array.from(new Set(productIds.map((p) => p.toLowerCase()))).sort();
    const res = await this.tx.client.query<StockItemDbRow>(
      `SELECT id, product_id, sku, product_name, quantity_on_hand, quantity_reserved,
              reorder_threshold, is_discontinued, updated_at_utc, xmin::text AS xmin
       FROM inventory.stock_items
       WHERE product_id = ANY($1::uuid[])
       ORDER BY product_id
       FOR UPDATE`,
      [orderedIds],
    );

    const map = new Map<string, StockItem>();
    for (const row of res.rows) {
      map.set(row.product_id.toLowerCase(), this.mapStockItem(row));
    }
    return map;
  }

  public async getReservationByOrderId(orderId: string): Promise<StockReservation | null> {
    const headRes = await this.tx.client.query<{
      id: string;
      order_id: string;
      order_number: string;
      recipient_name: string;
      shipping_street: string;
      shipping_city: string;
      shipping_country: string;
      shipping_postal_code: string;
      status: ReservationStatus;
      rejection_reason: string | null;
      created_at_utc: Date | string;
      updated_at_utc: Date | string;
    }>(
      `SELECT id, order_id, order_number, recipient_name, shipping_street, shipping_city,
              shipping_country, shipping_postal_code, status, rejection_reason,
              created_at_utc, updated_at_utc
       FROM inventory.stock_reservations
       WHERE order_id = $1::uuid
       FOR UPDATE`,
      [orderId],
    );
    const head = headRes.rows[0];
    if (!head) {
      return null;
    }

    const lineRes = await this.tx.client.query<{
      id: string;
      stock_reservation_id: string;
      product_id: string;
      sku: string;
      product_name: string;
      quantity: number | string;
    }>(
      `SELECT id, stock_reservation_id, product_id, sku, product_name, quantity
       FROM inventory.stock_reservation_lines
       WHERE stock_reservation_id = $1::uuid`,
      [head.id],
    );

    const lines: StockReservationLine[] = lineRes.rows.map((l) => ({
      id: l.id,
      stockReservationId: l.stock_reservation_id,
      productId: l.product_id,
      sku: l.sku,
      productName: l.product_name,
      quantity: Number(l.quantity),
    }));

    return StockReservation.rehydrate({
      id: head.id,
      orderId: head.order_id,
      orderNumber: head.order_number,
      recipientName: head.recipient_name,
      shippingStreet: head.shipping_street,
      shippingCity: head.shipping_city,
      shippingCountry: head.shipping_country,
      shippingPostalCode: head.shipping_postal_code,
      status: head.status,
      rejectionReason: head.rejection_reason,
      createdAtUtc: new Date(head.created_at_utc),
      updatedAtUtc: new Date(head.updated_at_utc),
      lines,
    });
  }

  public async insertStockItem(item: StockItem): Promise<void> {
    await this.tx.client.query(
      `INSERT INTO inventory.stock_items (
         id, product_id, sku, product_name, quantity_on_hand, quantity_reserved,
         reorder_threshold, is_discontinued, updated_at_utc
       ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9)`,
      [
        item.id,
        item.productId,
        item.sku,
        item.productName,
        item.quantityOnHand,
        item.quantityReserved,
        item.reorderThreshold,
        item.isDiscontinued,
        item.updatedAtUtc,
      ],
    );
    await insertOutboxMessages(this.tx, INVENTORY_SCHEMA, [item], this.wakeupSignal);
  }

  public async updateStockItem(item: StockItem): Promise<void> {
    await this.tx.client.query(
      `UPDATE inventory.stock_items
       SET quantity_on_hand = $2,
           quantity_reserved = $3,
           reorder_threshold = $4,
           is_discontinued = $5,
           updated_at_utc = $6
       WHERE id = $1::uuid`,
      [
        item.id,
        item.quantityOnHand,
        item.quantityReserved,
        item.reorderThreshold,
        item.isDiscontinued,
        item.updatedAtUtc,
      ],
    );
    await insertOutboxMessages(this.tx, INVENTORY_SCHEMA, [item], this.wakeupSignal);
  }

  public async insertMovement(movement: StockMovement): Promise<void> {
    await this.tx.client.query(
      `INSERT INTO inventory.stock_movements (
         id, stock_item_id, product_id, sku, movement_type, quantity_delta, reference, occurred_at_utc
       ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8)`,
      [
        movement.id,
        movement.stockItemId,
        movement.productId,
        movement.sku,
        movement.movementType,
        movement.quantityDelta,
        movement.reference,
        movement.occurredAtUtc,
      ],
    );
  }

  public async insertReservation(reservation: StockReservation): Promise<void> {
    await this.tx.client.query(
      `INSERT INTO inventory.stock_reservations (
         id, order_id, order_number, recipient_name, shipping_street, shipping_city,
         shipping_country, shipping_postal_code, status, rejection_reason, created_at_utc, updated_at_utc
       ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12)`,
      [
        reservation.id,
        reservation.orderId,
        reservation.orderNumber,
        reservation.recipientName,
        reservation.shippingStreet,
        reservation.shippingCity,
        reservation.shippingCountry,
        reservation.shippingPostalCode,
        reservation.status,
        reservation.rejectionReason,
        reservation.createdAtUtc,
        reservation.updatedAtUtc,
      ],
    );

    for (const line of reservation.lines) {
      await this.tx.client.query(
        `INSERT INTO inventory.stock_reservation_lines (
           id, stock_reservation_id, product_id, sku, product_name, quantity
         ) VALUES ($1, $2, $3, $4, $5, $6)`,
        [
          line.id,
          line.stockReservationId,
          line.productId,
          line.sku,
          line.productName,
          line.quantity,
        ],
      );
    }

    await insertOutboxMessages(this.tx, INVENTORY_SCHEMA, [reservation], this.wakeupSignal);
  }

  public async updateReservation(reservation: StockReservation): Promise<void> {
    await this.tx.client.query(
      `UPDATE inventory.stock_reservations
       SET status = $2,
           rejection_reason = $3,
           updated_at_utc = $4
       WHERE id = $1::uuid`,
      [reservation.id, reservation.status, reservation.rejectionReason, reservation.updatedAtUtc],
    );
    await insertOutboxMessages(this.tx, INVENTORY_SCHEMA, [reservation], this.wakeupSignal);
  }

  private mapStockItem(row: StockItemDbRow): StockItem {
    return StockItem.rehydrate({
      id: row.id,
      productId: row.product_id,
      sku: row.sku,
      productName: row.product_name,
      quantityOnHand: Number(row.quantity_on_hand),
      quantityReserved: Number(row.quantity_reserved),
      reorderThreshold: Number(row.reorder_threshold),
      isDiscontinued: Boolean(row.is_discontinued),
      updatedAtUtc: new Date(row.updated_at_utc),
      rowXmin: row.xmin ?? null,
    });
  }
}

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
    async runInTransaction<T>(work: (repo: StockRepository) => Promise<T>): Promise<T> {
      return runInSchemaTransaction(deps.pool, INVENTORY_SCHEMA, async (tx) => {
        const repo = new PgStockRepository(tx, wakeupSignal);
        return work(repo);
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

  const serializer = new OutboxSerializerRegistry();
  serializer.register("Inventory.OrderStockReservedDomainEvent", (raw) => ({
    id: String(raw["id"]),
    eventType: "Inventory.OrderStockReservedDomainEvent",
    occurredOnUtc: new Date(String(raw["occurredOnUtc"])),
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

  // Register 5 idempotent Inbox subscriptions
  const productPublishedInbox =
    createIdempotentIntegrationEventHandler<ProductPublishedIntegrationEvent>({
      pool: deps.pool,
      schemaName: INVENTORY_SCHEMA,
      innerHandler: createProductPublishedIntegrationEventHandler(provisionStockItemHandler),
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
      schemaName: INVENTORY_SCHEMA,
      innerHandler: createProductDiscontinuedIntegrationEventHandler(markStockDiscontinuedHandler),
    });
  deps.subscriptionRegistry.subscribe<ProductDiscontinuedIntegrationEvent>({
    eventTypeName: "ProductDiscontinuedIntegrationEvent",
    subscriptionName: "inventory.product-discontinued",
    handlerTypeName: productDiscontinuedInbox.handlerTypeName,
    handlerFactory: () => productDiscontinuedInbox,
  });

  const orderPlacedInbox = createIdempotentIntegrationEventHandler<OrderPlacedIntegrationEvent>({
    pool: deps.pool,
    schemaName: INVENTORY_SCHEMA,
    innerHandler: createOrderPlacedIntegrationEventHandler(reserveOrderStockHandler),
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
      schemaName: INVENTORY_SCHEMA,
      innerHandler: createInventoryOrderCancelledIntegrationEventHandler(releaseOrderStockHandler),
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
      schemaName: INVENTORY_SCHEMA,
      innerHandler: createInventoryShipmentDispatchedIntegrationEventHandler(
        commitDispatchedStockHandler,
      ),
    });
  deps.subscriptionRegistry.subscribe<ShipmentDispatchedIntegrationEvent>({
    eventTypeName: "ShipmentDispatchedIntegrationEvent",
    subscriptionName: "inventory.shipment-dispatched",
    handlerTypeName: shipmentDispatchedInbox.handlerTypeName,
    handlerFactory: () => shipmentDispatchedInbox,
  });

  const router = createInventoryRouter({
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
