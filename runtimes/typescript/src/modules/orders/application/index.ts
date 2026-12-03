import {
  type Clock,
  type CommandHandler,
  type DbQueryExecutor,
  type DomainEventHandler,
  type IEventBus,
  type IIntegrationEventHandler,
  OrbitApplicationError,
  type PagedList,
  type QueryHandler,
  createPagedList,
  isValidUuid,
  withValidation,
} from "../../../common/application/index.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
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
  Customer,
  Order,
  type OrderCancelledDomainEvent,
  OrderErrors,
  type OrderLineSnapshot,
  type OrderPlacedDomainEvent,
  type OrdersUnitOfWork,
} from "../domain/index.js";
import {
  createOrderCancelledIntegrationEvent,
  createOrderPlacedIntegrationEvent,
} from "../integration-events/index.js";

export interface OrderItemResponse {
  readonly id: string;
  readonly productId: string;
  readonly sku: string;
  readonly productName: string;
  readonly quantity: number;
  readonly unitPrice: number;
  readonly lineTotal: number;
}

export interface OrderResponse {
  readonly id: string;
  readonly orderNumber: string;
  readonly customerId: string;
  readonly customerName: string;
  readonly customerEmail: string;
  readonly shippingStreet: string;
  readonly shippingCity: string;
  readonly shippingCountry: string;
  readonly shippingPostalCode: string;
  readonly currency: string;
  readonly totalAmount: number;
  readonly status: string;
  readonly carrier: string | null;
  readonly trackingCode: string | null;
  readonly rejectionReason: string | null;
  readonly cancellationReason: string | null;
  readonly createdAtUtc: string;
  readonly updatedAtUtc: string;
  readonly items: readonly OrderItemResponse[];
}

export interface OrdersOverviewResponse {
  readonly totalOrders: number;
  readonly pendingStockCount: number;
  readonly confirmedCount: number;
  readonly shippedCount: number;
  readonly deliveredCount: number;
  readonly rejectedOrCancelledCount: number;
  readonly confirmedRevenue: number;
}

export interface UpsertCustomerCommand {
  readonly customerId: string;
  readonly email: string;
  readonly firstName: string;
  readonly lastName: string;
}

export function createUpsertCustomerCommandHandler(deps: {
  unitOfWork: OrdersUnitOfWork;
  clock: Clock;
}): CommandHandler<UpsertCustomerCommand, void> {
  return {
    async handle(command: UpsertCustomerCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async ({ customers }) => {
        const existing = await customers.getById(command.customerId);
        if (!existing) {
          const created = Customer.create({
            id: command.customerId,
            email: command.email,
            firstName: command.firstName,
            lastName: command.lastName,
            createdAtUtc: deps.clock.utcNow(),
          });
          await customers.insert(created);
        } else {
          existing.updateName(command.firstName, command.lastName);
          await customers.update(existing);
        }
        return Result.ok();
      });
    },
  };
}

export interface PlaceOrderLineRequest {
  readonly productId: string;
  readonly quantity: number;
}

export interface PlaceOrderCommand {
  readonly customerId: string;
  readonly fallbackEmail: string | null;
  readonly fallbackCustomerName: string | null;
  readonly shippingStreet: string;
  readonly shippingCity: string;
  readonly shippingCountry: string;
  readonly shippingPostalCode: string;
  readonly items: readonly PlaceOrderLineRequest[];
}

function validatePlaceOrder(cmd: PlaceOrderCommand): readonly DomainError[] {
  const errors: DomainError[] = [];
  if (!isValidUuid(cmd.customerId)) {
    errors.push(Errors.validationItem("CustomerId.Invalid", "Valid customerId is required."));
  }
  if (
    typeof cmd.shippingStreet !== "string" ||
    cmd.shippingStreet.trim().length === 0 ||
    cmd.shippingStreet.length > 250
  ) {
    errors.push(
      Errors.validationItem("ShippingStreet.Invalid", "Shipping street is required (max 250 chars)."),
    );
  }
  if (
    typeof cmd.shippingCity !== "string" ||
    cmd.shippingCity.trim().length === 0 ||
    cmd.shippingCity.length > 100
  ) {
    errors.push(
      Errors.validationItem("ShippingCity.Invalid", "Shipping city is required (max 100 chars)."),
    );
  }
  if (
    typeof cmd.shippingCountry !== "string" ||
    cmd.shippingCountry.trim().length === 0 ||
    cmd.shippingCountry.length > 100
  ) {
    errors.push(
      Errors.validationItem(
        "ShippingCountry.Invalid",
        "Shipping country is required (max 100 chars).",
      ),
    );
  }
  if (
    typeof cmd.shippingPostalCode !== "string" ||
    cmd.shippingPostalCode.trim().length === 0 ||
    cmd.shippingPostalCode.length > 30
  ) {
    errors.push(
      Errors.validationItem(
        "ShippingPostalCode.Invalid",
        "Shipping postal code is required (max 30 chars).",
      ),
    );
  }
  if (!Array.isArray(cmd.items) || cmd.items.length === 0) {
    errors.push(Errors.validationItem("Items.Empty", "At least one order line item is required."));
  } else {
    for (const line of cmd.items) {
      if (!line || !isValidUuid(line.productId)) {
        errors.push(
          Errors.validationItem("Items.ProductId.Invalid", "Each line item requires a valid productId."),
        );
      }
      if (
        !line ||
        typeof line.quantity !== "number" ||
        !Number.isInteger(line.quantity) ||
        line.quantity <= 0 ||
        line.quantity > 10_000
      ) {
        errors.push(
          Errors.validationItem(
            "Items.Quantity.Invalid",
            "Line item quantity must be an integer between 1 and 10000.",
          ),
        );
      }
    }
  }
  return errors;
}

export function createPlaceOrderCommandHandler(deps: {
  unitOfWork: OrdersUnitOfWork;
  catalogPublicApi: ICatalogPublicApi;
  clock: Clock;
}): CommandHandler<PlaceOrderCommand, string> {
  return withValidation(validatePlaceOrder, {
    async handle(command: PlaceOrderCommand): Promise<Result<string>> {
      const consolidatedMap = new Map<string, { productId: string; quantity: number }>();
      for (const item of command.items) {
        const key = item.productId.toLowerCase();
        const existing = consolidatedMap.get(key);
        if (existing) {
          consolidatedMap.set(key, {
            productId: existing.productId,
            quantity: existing.quantity + item.quantity,
          });
        } else {
          consolidatedMap.set(key, { productId: item.productId, quantity: item.quantity });
        }
      }
      const consolidatedLines = Array.from(consolidatedMap.values());
      const productIds = consolidatedLines.map((l) => l.productId);

      const activeProducts = await deps.catalogPublicApi.getActiveProductsByIds(productIds);

      const snapshots: OrderLineSnapshot[] = [];
      let orderCurrency: string | null = null;

      for (const requested of consolidatedLines) {
        const product = activeProducts.get(requested.productId.toLowerCase());
        if (!product) {
          return Result.fail<string>(OrderErrors.productUnavailable(requested.productId));
        }

        if (orderCurrency === null) {
          orderCurrency = product.currency;
        } else if (orderCurrency.toUpperCase() !== product.currency.toUpperCase()) {
          return Result.fail<string>(OrderErrors.mixedCurrenciesNotSupported);
        }

        snapshots.push({
          productId: product.productId,
          sku: product.sku,
          productName: product.name,
          quantity: requested.quantity,
          unitPrice: product.unitPrice,
        });
      }

      const utcNow = deps.clock.utcNow();
      return deps.unitOfWork.runInTransaction(async ({ customers, orders }) => {
        let customer = await customers.getById(command.customerId);
        if (!customer) {
          if (!command.fallbackEmail || command.fallbackEmail.trim().length === 0) {
            return Result.fail<string>(OrderErrors.customerNotFound(command.customerId));
          }
          const fallbackName =
            command.fallbackCustomerName && command.fallbackCustomerName.trim().length > 0
              ? command.fallbackCustomerName.trim()
              : (command.fallbackEmail.split("@")[0] ?? "Customer");

          customer = Customer.create({
            id: command.customerId,
            email: command.fallbackEmail,
            firstName: fallbackName,
            lastName: "",
            createdAtUtc: utcNow,
          });
          await customers.insert(customer);
        }

        const createResult = Order.create({
          customerId: customer.id,
          customerName: customer.fullName,
          recipientName: command.fallbackCustomerName,
          customerEmail: customer.email,
          shippingStreet: command.shippingStreet,
          shippingCity: command.shippingCity,
          shippingCountry: command.shippingCountry,
          shippingPostalCode: command.shippingPostalCode,
          currency: orderCurrency ?? "USD",
          lineSnapshots: snapshots,
          utcNow,
        });

        if (createResult.isFailure) {
          return Result.fail<string>(createResult.error);
        }

        await orders.insert(createResult.value);
        return Result.ok(createResult.value.id);
      });
    },
  });
}

export interface CancelOrderCommand {
  readonly orderId: string;
  readonly reason: string;
}

export function createCancelOrderCommandHandler(deps: {
  unitOfWork: OrdersUnitOfWork;
  clock: Clock;
}): CommandHandler<CancelOrderCommand, void> {
  return withValidation(
    (cmd) => {
      const errs: DomainError[] = [];
      if (!isValidUuid(cmd.orderId)) {
        errs.push(Errors.validationItem("OrderId.Invalid", "Valid orderId is required."));
      }
      if (typeof cmd.reason !== "string" || cmd.reason.length > 500) {
        errs.push(Errors.validationItem("Reason.Invalid", "Cancellation reason max 500 chars."));
      }
      return errs;
    },
    {
      async handle(command: CancelOrderCommand): Promise<Result<void>> {
        return deps.unitOfWork.runInTransaction(async ({ orders }) => {
          const order = await orders.getById(command.orderId);
          if (!order) {
            return Result.fail(OrderErrors.notFound(command.orderId));
          }

          const res = order.cancel(command.reason, deps.clock.utcNow());
          if (res.isFailure) {
            return res;
          }

          await orders.update(order);
          return Result.ok();
        });
      },
    },
  );
}

export interface ConfirmOrderStockCommand {
  readonly orderId: string;
}

export function createConfirmOrderStockCommandHandler(deps: {
  unitOfWork: OrdersUnitOfWork;
  clock: Clock;
}): CommandHandler<ConfirmOrderStockCommand, void> {
  return {
    async handle(command: ConfirmOrderStockCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async ({ orders }) => {
        const order = await orders.getById(command.orderId);
        if (!order) {
          return Result.ok();
        }
        order.confirmStock(deps.clock.utcNow());
        await orders.update(order);
        return Result.ok();
      });
    },
  };
}

export interface RejectOrderStockCommand {
  readonly orderId: string;
  readonly reason: string;
}

export function createRejectOrderStockCommandHandler(deps: {
  unitOfWork: OrdersUnitOfWork;
  clock: Clock;
}): CommandHandler<RejectOrderStockCommand, void> {
  return {
    async handle(command: RejectOrderStockCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async ({ orders }) => {
        const order = await orders.getById(command.orderId);
        if (!order) {
          return Result.ok();
        }
        order.rejectNoStock(command.reason, deps.clock.utcNow());
        await orders.update(order);
        return Result.ok();
      });
    },
  };
}

export interface MarkOrderShippedCommand {
  readonly orderId: string;
  readonly carrier: string;
  readonly trackingCode: string;
}

export function createMarkOrderShippedCommandHandler(deps: {
  unitOfWork: OrdersUnitOfWork;
  clock: Clock;
}): CommandHandler<MarkOrderShippedCommand, void> {
  return {
    async handle(command: MarkOrderShippedCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async ({ orders }) => {
        const order = await orders.getById(command.orderId);
        if (!order) {
          return Result.ok();
        }
        order.markShipped(command.carrier, command.trackingCode, deps.clock.utcNow());
        await orders.update(order);
        return Result.ok();
      });
    },
  };
}

export interface MarkOrderDeliveredCommand {
  readonly orderId: string;
}

export function createMarkOrderDeliveredCommandHandler(deps: {
  unitOfWork: OrdersUnitOfWork;
  clock: Clock;
}): CommandHandler<MarkOrderDeliveredCommand, void> {
  return {
    async handle(command: MarkOrderDeliveredCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async ({ orders }) => {
        const order = await orders.getById(command.orderId);
        if (!order) {
          return Result.ok();
        }
        order.markDelivered(deps.clock.utcNow());
        await orders.update(order);
        return Result.ok();
      });
    },
  };
}

interface OrderHeadSqlRow extends Record<string, unknown> {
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
  status: string;
  carrier: string | null;
  tracking_code: string | null;
  rejection_reason: string | null;
  cancellation_reason: string | null;
  created_at_utc: Date | string;
  updated_at_utc: Date | string;
}

interface OrderItemSqlRow extends Record<string, unknown> {
  order_id: string;
  id: string;
  product_id: string;
  sku: string;
  product_name: string;
  quantity: number | string;
  unit_price: string | number;
  line_total: string | number;
}

function mapOrderHead(row: OrderHeadSqlRow, items: readonly OrderItemResponse[]): OrderResponse {
  return {
    id: row.id,
    orderNumber: row.order_number,
    customerId: row.customer_id,
    customerName: row.customer_name,
    customerEmail: row.customer_email,
    shippingStreet: row.shipping_street,
    shippingCity: row.shipping_city,
    shippingCountry: row.shipping_country,
    shippingPostalCode: row.shipping_postal_code,
    currency: row.currency,
    totalAmount: Number(row.total_amount),
    status: row.status,
    carrier: row.carrier ?? null,
    trackingCode: row.tracking_code ?? null,
    rejectionReason: row.rejection_reason ?? null,
    cancellationReason: row.cancellation_reason ?? null,
    createdAtUtc: new Date(row.created_at_utc).toISOString(),
    updatedAtUtc: new Date(row.updated_at_utc).toISOString(),
    items,
  };
}

export interface GetOrderByIdQuery {
  readonly orderId: string;
}

export function createGetOrderByIdQueryHandler(
  db: DbQueryExecutor,
): QueryHandler<GetOrderByIdQuery, OrderResponse> {
  return {
    async handle(query: GetOrderByIdQuery): Promise<Result<OrderResponse>> {
      const headSql = `
        SELECT
          o.id,
          o.order_number,
          o.customer_id,
          o.customer_name,
          o.customer_email,
          o.shipping_street,
          o.shipping_city,
          o.shipping_country,
          o.shipping_postal_code,
          o.currency,
          o.total_amount,
          o.status,
          o.carrier,
          o.tracking_code,
          o.rejection_reason,
          o.cancellation_reason,
          o.created_at_utc,
          o.updated_at_utc
        FROM orders.orders o
        WHERE o.id = $1::uuid
      `;
      const headRows = await db.query<OrderHeadSqlRow>(headSql, [query.orderId]);
      const head = headRows[0];
      if (!head) {
        return Result.fail<OrderResponse>(OrderErrors.notFound(query.orderId));
      }

      const itemsSql = `
        SELECT
          oi.order_id,
          oi.id,
          oi.product_id,
          oi.sku,
          oi.product_name,
          oi.quantity,
          oi.unit_price,
          oi.line_total
        FROM orders.order_items oi
        WHERE oi.order_id = $1::uuid
        ORDER BY oi.sku ASC
      `;
      const itemRows = await db.query<OrderItemSqlRow>(itemsSql, [query.orderId]);
      const items: OrderItemResponse[] = itemRows.map((r) => ({
        id: r.id,
        productId: r.product_id,
        sku: r.sku,
        productName: r.product_name,
        quantity: Number(r.quantity),
        unitPrice: Number(r.unit_price),
        lineTotal: Number(r.line_total),
      }));

      return Result.ok(mapOrderHead(head, items));
    },
  };
}

export interface GetOrdersQuery {
  readonly customerId?: string | null;
  readonly status?: string | null;
  readonly page?: number;
  readonly pageSize?: number;
}

export function createGetOrdersQueryHandler(
  db: DbQueryExecutor,
): QueryHandler<GetOrdersQuery, PagedList<OrderResponse>> {
  return {
    async handle(query: GetOrdersQuery): Promise<Result<PagedList<OrderResponse>>> {
      const page = Math.max(1, Math.trunc(query.page ?? 1));
      const pageSize = Math.min(100, Math.max(1, Math.trunc(query.pageSize ?? 25)));
      const offset = (page - 1) * pageSize;

      const customerId =
        query.customerId && query.customerId.trim().length > 0 ? query.customerId.trim() : null;
      const status = query.status && query.status.trim().length > 0 ? query.status.trim() : null;

      const countSql = `
        SELECT COUNT(*)::int AS total_count
        FROM orders.orders o
        WHERE ($1::uuid IS NULL OR o.customer_id = $1::uuid)
          AND ($2::varchar IS NULL OR o.status = $2::varchar)
      `;
      const countRows = await db.query<{ total_count: number | string }>(countSql, [
        customerId,
        status,
      ]);
      const totalCount = Number(countRows[0]?.total_count ?? 0);

      const headsSql = `
        SELECT
          o.id,
          o.order_number,
          o.customer_id,
          o.customer_name,
          o.customer_email,
          o.shipping_street,
          o.shipping_city,
          o.shipping_country,
          o.shipping_postal_code,
          o.currency,
          o.total_amount,
          o.status,
          o.carrier,
          o.tracking_code,
          o.rejection_reason,
          o.cancellation_reason,
          o.created_at_utc,
          o.updated_at_utc
        FROM orders.orders o
        WHERE ($1::uuid IS NULL OR o.customer_id = $1::uuid)
          AND ($2::varchar IS NULL OR o.status = $2::varchar)
        ORDER BY o.created_at_utc DESC
        LIMIT $3 OFFSET $4
      `;
      const heads = await db.query<OrderHeadSqlRow>(headsSql, [customerId, status, pageSize, offset]);
      if (heads.length === 0) {
        return Result.ok(createPagedList([], page, pageSize, totalCount));
      }

      const orderIds = heads.map((h) => h.id);
      const itemsSql = `
        SELECT
          oi.order_id,
          oi.id,
          oi.product_id,
          oi.sku,
          oi.product_name,
          oi.quantity,
          oi.unit_price,
          oi.line_total
        FROM orders.order_items oi
        WHERE oi.order_id = ANY($1::uuid[])
        ORDER BY oi.sku ASC
      `;
      const itemRows = await db.query<OrderItemSqlRow>(itemsSql, [orderIds]);

      const byOrder = new Map<string, OrderItemResponse[]>();
      for (const r of itemRows) {
        const key = r.order_id.toLowerCase();
        const list = byOrder.get(key) ?? [];
        list.push({
          id: r.id,
          productId: r.product_id,
          sku: r.sku,
          productName: r.product_name,
          quantity: Number(r.quantity),
          unitPrice: Number(r.unit_price),
          lineTotal: Number(r.line_total),
        });
        byOrder.set(key, list);
      }

      const items = heads.map((h) => mapOrderHead(h, byOrder.get(h.id.toLowerCase()) ?? []));
      return Result.ok(createPagedList(items, page, pageSize, totalCount));
    },
  };
}

export type GetOrdersOverviewQuery = Record<string, never>;

interface OverviewSqlRow extends Record<string, unknown> {
  total_orders: number | string;
  pending_stock_count: number | string;
  confirmed_count: number | string;
  shipped_count: number | string;
  delivered_count: number | string;
  rejected_or_cancelled_count: number | string;
  confirmed_revenue: number | string;
}

export function createGetOrdersOverviewQueryHandler(
  db: DbQueryExecutor,
): QueryHandler<GetOrdersOverviewQuery, OrdersOverviewResponse> {
  return {
    async handle(_query: GetOrdersOverviewQuery): Promise<Result<OrdersOverviewResponse>> {
      const sql = `
        SELECT
          COUNT(*)::int AS total_orders,
          COUNT(*) FILTER (WHERE status = 'PendingStock')::int AS pending_stock_count,
          COUNT(*) FILTER (WHERE status = 'Confirmed')::int AS confirmed_count,
          COUNT(*) FILTER (WHERE status = 'Shipped')::int AS shipped_count,
          COUNT(*) FILTER (WHERE status = 'Delivered')::int AS delivered_count,
          COUNT(*) FILTER (WHERE status IN ('StockRejected', 'Cancelled'))::int AS rejected_or_cancelled_count,
          COALESCE(SUM(total_amount) FILTER (WHERE status IN ('Confirmed', 'Shipped', 'Delivered')), 0) AS confirmed_revenue
        FROM orders.orders
      `;
      const rows = await db.query<OverviewSqlRow>(sql);
      const r = rows[0];
      return Result.ok({
        totalOrders: Number(r?.total_orders ?? 0),
        pendingStockCount: Number(r?.pending_stock_count ?? 0),
        confirmedCount: Number(r?.confirmed_count ?? 0),
        shippedCount: Number(r?.shipped_count ?? 0),
        deliveredCount: Number(r?.delivered_count ?? 0),
        rejectedOrCancelledCount: Number(r?.rejected_or_cancelled_count ?? 0),
        confirmedRevenue: Number(r?.confirmed_revenue ?? 0),
      });
    },
  };
}

export function createOrderPlacedDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<OrderPlacedDomainEvent> {
  return {
    handlerName: "Orders.OrderPlacedDomainEventHandler",
    eventType: "Orders.OrderPlacedDomainEvent",
    async handle(domainEvent: OrderPlacedDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createOrderPlacedIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          orderId: domainEvent.orderId,
          orderNumber: domainEvent.orderNumber,
          customerId: domainEvent.customerId,
          customerName: domainEvent.customerName,
          customerEmail: domainEvent.customerEmail,
          shippingStreet: domainEvent.shippingStreet,
          shippingCity: domainEvent.shippingCity,
          shippingCountry: domainEvent.shippingCountry,
          shippingPostalCode: domainEvent.shippingPostalCode,
          items: domainEvent.items.map((i) => ({
            productId: i.productId,
            sku: i.sku,
            productName: i.productName,
            quantity: i.quantity,
            unitPrice: i.unitPrice,
          })),
        }),
      );
    },
  };
}

export function createOrderCancelledDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<OrderCancelledDomainEvent> {
  return {
    handlerName: "Orders.OrderCancelledDomainEventHandler",
    eventType: "Orders.OrderCancelledDomainEvent",
    async handle(domainEvent: OrderCancelledDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createOrderCancelledIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          orderId: domainEvent.orderId,
          orderNumber: domainEvent.orderNumber,
          reason: domainEvent.reason,
        }),
      );
    },
  };
}

export function createOrdersUserRegisteredIntegrationEventHandler(
  handler: CommandHandler<UpsertCustomerCommand, void>,
): IIntegrationEventHandler<UserRegisteredIntegrationEvent> {
  return {
    handlerTypeName: "UserRegisteredIntegrationEventHandler",
    async handle(integrationEvent: UserRegisteredIntegrationEvent): Promise<void> {
      const res = await handler.handle({
        customerId: integrationEvent.userId,
        email: integrationEvent.email,
        firstName: integrationEvent.firstName,
        lastName: integrationEvent.lastName,
      });
      if (res.isFailure) {
        throw new OrbitApplicationError("UpsertCustomerCommand", res.error);
      }
    },
  };
}

export function createOrdersUserProfileUpdatedIntegrationEventHandler(
  unitOfWork: OrdersUnitOfWork,
): IIntegrationEventHandler<UserProfileUpdatedIntegrationEvent> {
  return {
    handlerTypeName: "UserProfileUpdatedIntegrationEventHandler",
    async handle(integrationEvent: UserProfileUpdatedIntegrationEvent): Promise<void> {
      await unitOfWork.runInTransaction(async ({ customers }) => {
        const existing = await customers.getById(integrationEvent.userId);
        if (!existing) {
          return;
        }
        existing.updateName(integrationEvent.firstName, integrationEvent.lastName);
        await customers.update(existing);
      });
    },
  };
}

export function createOrdersOrderStockReservedIntegrationEventHandler(
  handler: CommandHandler<ConfirmOrderStockCommand, void>,
): IIntegrationEventHandler<OrderStockReservedIntegrationEvent> {
  return {
    handlerTypeName: "OrderStockReservedIntegrationEventHandler",
    async handle(integrationEvent: OrderStockReservedIntegrationEvent): Promise<void> {
      const res = await handler.handle({ orderId: integrationEvent.orderId });
      if (res.isFailure) {
        throw new OrbitApplicationError("ConfirmOrderStockCommand", res.error);
      }
    },
  };
}

export function createOrdersOrderStockRejectedIntegrationEventHandler(
  handler: CommandHandler<RejectOrderStockCommand, void>,
): IIntegrationEventHandler<OrderStockRejectedIntegrationEvent> {
  return {
    handlerTypeName: "OrderStockRejectedIntegrationEventHandler",
    async handle(integrationEvent: OrderStockRejectedIntegrationEvent): Promise<void> {
      const res = await handler.handle({
        orderId: integrationEvent.orderId,
        reason: integrationEvent.reason,
      });
      if (res.isFailure) {
        throw new OrbitApplicationError("RejectOrderStockCommand", res.error);
      }
    },
  };
}

export function createOrdersShipmentDispatchedIntegrationEventHandler(
  handler: CommandHandler<MarkOrderShippedCommand, void>,
): IIntegrationEventHandler<ShipmentDispatchedIntegrationEvent> {
  return {
    handlerTypeName: "ShipmentDispatchedIntegrationEventHandler",
    async handle(integrationEvent: ShipmentDispatchedIntegrationEvent): Promise<void> {
      const res = await handler.handle({
        orderId: integrationEvent.orderId,
        carrier: integrationEvent.carrier,
        trackingCode: integrationEvent.trackingCode,
      });
      if (res.isFailure) {
        throw new OrbitApplicationError("MarkOrderShippedCommand", res.error);
      }
    },
  };
}

export function createOrdersShipmentDeliveredIntegrationEventHandler(
  handler: CommandHandler<MarkOrderDeliveredCommand, void>,
): IIntegrationEventHandler<ShipmentDeliveredIntegrationEvent> {
  return {
    handlerTypeName: "ShipmentDeliveredIntegrationEventHandler",
    async handle(integrationEvent: ShipmentDeliveredIntegrationEvent): Promise<void> {
      const res = await handler.handle({ orderId: integrationEvent.orderId });
      if (res.isFailure) {
        throw new OrbitApplicationError("MarkOrderDeliveredCommand", res.error);
      }
    },
  };
}
