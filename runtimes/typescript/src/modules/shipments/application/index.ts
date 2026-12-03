import {
  type Clock,
  type CommandHandler,
  type DbQueryExecutor,
  type DomainEventHandler,
  type IEventBus,
  type IIntegrationEventHandler,
  OrbitApplicationError,
  type QueryHandler,
  isValidUuid,
  withValidation,
} from "../../../common/application/index.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import type { OrderStockReservedIntegrationEvent } from "../../inventory/integration-events/index.js";
import type { OrderCancelledIntegrationEvent } from "../../orders/integration-events/index.js";
import {
  Shipment,
  type ShipmentDeliveredDomainEvent,
  type ShipmentDispatchedDomainEvent,
  ShipmentErrors,
  type ShipmentItemInput,
  type ShipmentsUnitOfWork,
} from "../domain/index.js";
import {
  createShipmentDeliveredIntegrationEvent,
  createShipmentDispatchedIntegrationEvent,
} from "../integration-events/index.js";

export interface ShipmentItemResponse {
  readonly id: string;
  readonly productId: string;
  readonly sku: string;
  readonly productName: string;
  readonly quantity: number;
}

export interface ShipmentResponse {
  readonly id: string;
  readonly shipmentNumber: string;
  readonly orderId: string;
  readonly orderNumber: string;
  readonly recipientName: string;
  readonly shippingStreet: string;
  readonly shippingCity: string;
  readonly shippingCountry: string;
  readonly shippingPostalCode: string;
  readonly status: string;
  readonly carrier: string | null;
  readonly trackingCode: string | null;
  readonly createdAtUtc: string;
  readonly dispatchedAtUtc: string | null;
  readonly deliveredAtUtc: string | null;
  readonly items: readonly ShipmentItemResponse[];
}

export interface CreateShipmentForOrderCommand {
  readonly orderId: string;
  readonly orderNumber: string;
  readonly recipientName: string;
  readonly shippingStreet: string;
  readonly shippingCity: string;
  readonly shippingCountry: string;
  readonly shippingPostalCode: string;
  readonly items: readonly ShipmentItemInput[];
}

export function createCreateShipmentForOrderCommandHandler(deps: {
  unitOfWork: ShipmentsUnitOfWork;
  clock: Clock;
}): CommandHandler<CreateShipmentForOrderCommand, string> {
  return {
    async handle(command: CreateShipmentForOrderCommand): Promise<Result<string>> {
      return deps.unitOfWork.runInTransaction(async (repo) => {
        const existing = await repo.getByOrderId(command.orderId);
        if (existing) {
          return Result.ok(existing.id);
        }

        const shipment = Shipment.create({
          orderId: command.orderId,
          orderNumber: command.orderNumber,
          recipientName: command.recipientName,
          shippingStreet: command.shippingStreet,
          shippingCity: command.shippingCity,
          shippingCountry: command.shippingCountry,
          shippingPostalCode: command.shippingPostalCode,
          items: command.items,
          utcNow: deps.clock.utcNow(),
        });

        await repo.insert(shipment);
        return Result.ok(shipment.id);
      });
    },
  };
}

export interface StartShipmentPickingCommand {
  readonly shipmentId: string;
}

export function createStartShipmentPickingCommandHandler(deps: {
  unitOfWork: ShipmentsUnitOfWork;
  clock: Clock;
}): CommandHandler<StartShipmentPickingCommand, void> {
  return withValidation(
    (cmd) =>
      isValidUuid(cmd.shipmentId)
        ? []
        : [Errors.validationItem("ShipmentId.Invalid", "Valid shipmentId is required.")],
    {
      async handle(command: StartShipmentPickingCommand): Promise<Result<void>> {
        return deps.unitOfWork.runInTransaction(async (repo) => {
          const shipment = await repo.getById(command.shipmentId);
          if (!shipment) {
            return Result.fail(ShipmentErrors.notFound(command.shipmentId));
          }
          const res = shipment.startPicking(deps.clock.utcNow());
          if (res.isFailure) {
            return res;
          }
          await repo.update(shipment);
          return Result.ok();
        });
      },
    },
  );
}

export interface MarkShipmentPackedCommand {
  readonly shipmentId: string;
}

export function createMarkShipmentPackedCommandHandler(deps: {
  unitOfWork: ShipmentsUnitOfWork;
  clock: Clock;
}): CommandHandler<MarkShipmentPackedCommand, void> {
  return withValidation(
    (cmd) =>
      isValidUuid(cmd.shipmentId)
        ? []
        : [Errors.validationItem("ShipmentId.Invalid", "Valid shipmentId is required.")],
    {
      async handle(command: MarkShipmentPackedCommand): Promise<Result<void>> {
        return deps.unitOfWork.runInTransaction(async (repo) => {
          const shipment = await repo.getById(command.shipmentId);
          if (!shipment) {
            return Result.fail(ShipmentErrors.notFound(command.shipmentId));
          }
          const res = shipment.markPacked(deps.clock.utcNow());
          if (res.isFailure) {
            return res;
          }
          await repo.update(shipment);
          return Result.ok();
        });
      },
    },
  );
}

export interface DispatchShipmentCommand {
  readonly shipmentId: string;
  readonly carrier: string;
  readonly trackingCode?: string | null;
}

export function createDispatchShipmentCommandHandler(deps: {
  unitOfWork: ShipmentsUnitOfWork;
  clock: Clock;
}): CommandHandler<DispatchShipmentCommand, void> {
  return withValidation(
    (cmd) => {
      const errs: DomainError[] = [];
      if (!isValidUuid(cmd.shipmentId)) {
        errs.push(Errors.validationItem("ShipmentId.Invalid", "Valid shipmentId is required."));
      }
      if (typeof cmd.carrier !== "string" || cmd.carrier.trim().length === 0 || cmd.carrier.length > 80) {
        errs.push(
          Errors.validationItem("Carrier.Invalid", "Carrier is required and must be <= 80 chars."),
        );
      }
      if (
        cmd.trackingCode !== undefined &&
        cmd.trackingCode !== null &&
        cmd.trackingCode.length > 80
      ) {
        errs.push(
          Errors.validationItem("TrackingCode.Invalid", "Tracking code must be <= 80 chars."),
        );
      }
      return errs;
    },
    {
      async handle(command: DispatchShipmentCommand): Promise<Result<void>> {
        return deps.unitOfWork.runInTransaction(async (repo) => {
          const shipment = await repo.getById(command.shipmentId);
          if (!shipment) {
            return Result.fail(ShipmentErrors.notFound(command.shipmentId));
          }
          const res = shipment.dispatch(
            command.carrier,
            command.trackingCode,
            deps.clock.utcNow(),
          );
          if (res.isFailure) {
            return res;
          }
          await repo.update(shipment);
          return Result.ok();
        });
      },
    },
  );
}

export interface ConfirmShipmentDeliveryCommand {
  readonly shipmentId: string;
}

export function createConfirmShipmentDeliveryCommandHandler(deps: {
  unitOfWork: ShipmentsUnitOfWork;
  clock: Clock;
}): CommandHandler<ConfirmShipmentDeliveryCommand, void> {
  return withValidation(
    (cmd) =>
      isValidUuid(cmd.shipmentId)
        ? []
        : [Errors.validationItem("ShipmentId.Invalid", "Valid shipmentId is required.")],
    {
      async handle(command: ConfirmShipmentDeliveryCommand): Promise<Result<void>> {
        return deps.unitOfWork.runInTransaction(async (repo) => {
          const shipment = await repo.getById(command.shipmentId);
          if (!shipment) {
            return Result.fail(ShipmentErrors.notFound(command.shipmentId));
          }
          const res = shipment.confirmDelivery(deps.clock.utcNow());
          if (res.isFailure) {
            return res;
          }
          await repo.update(shipment);
          return Result.ok();
        });
      },
    },
  );
}

export interface CancelShipmentByOrderCommand {
  readonly orderId: string;
}

export function createCancelShipmentByOrderCommandHandler(deps: {
  unitOfWork: ShipmentsUnitOfWork;
  clock: Clock;
}): CommandHandler<CancelShipmentByOrderCommand, void> {
  return {
    async handle(command: CancelShipmentByOrderCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async (repo) => {
        const shipment = await repo.getByOrderId(command.orderId);
        if (!shipment) {
          return Result.ok();
        }
        const res = shipment.cancelBeforeDispatch(deps.clock.utcNow());
        if (res.isFailure) {
          // Preserve warehouse integrity if already dispatched/delivered
          return Result.ok();
        }
        await repo.update(shipment);
        return Result.ok();
      });
    },
  };
}

interface ShipmentHeadSqlRow extends Record<string, unknown> {
  id: string;
  shipment_number: string;
  order_id: string;
  order_number: string;
  recipient_name: string;
  shipping_street: string;
  shipping_city: string;
  shipping_country: string;
  shipping_postal_code: string;
  status: string;
  carrier: string | null;
  tracking_code: string | null;
  created_at_utc: Date | string;
  dispatched_at_utc: Date | string | null;
  delivered_at_utc: Date | string | null;
}

interface ShipmentItemSqlRow extends Record<string, unknown> {
  shipment_id: string;
  id: string;
  product_id: string;
  sku: string;
  product_name: string;
  quantity: number | string;
}

function mapShipmentHead(
  row: ShipmentHeadSqlRow,
  items: readonly ShipmentItemResponse[],
): ShipmentResponse {
  return {
    id: row.id,
    shipmentNumber: row.shipment_number,
    orderId: row.order_id,
    orderNumber: row.order_number,
    recipientName: row.recipient_name,
    shippingStreet: row.shipping_street,
    shippingCity: row.shipping_city,
    shippingCountry: row.shipping_country,
    shippingPostalCode: row.shipping_postal_code,
    status: row.status,
    carrier: row.carrier ?? null,
    trackingCode: row.tracking_code ?? null,
    createdAtUtc: new Date(row.created_at_utc).toISOString(),
    dispatchedAtUtc: row.dispatched_at_utc ? new Date(row.dispatched_at_utc).toISOString() : null,
    deliveredAtUtc: row.delivered_at_utc ? new Date(row.delivered_at_utc).toISOString() : null,
    items,
  };
}

export interface GetShipmentsQuery {
  readonly status?: string | null;
}

export function createGetShipmentsQueryHandler(
  db: DbQueryExecutor,
): QueryHandler<GetShipmentsQuery, readonly ShipmentResponse[]> {
  return {
    async handle(query: GetShipmentsQuery): Promise<Result<readonly ShipmentResponse[]>> {
      const status = query.status && query.status.trim().length > 0 ? query.status.trim() : null;
      const headSql = `
        SELECT
          s.id,
          s.shipment_number,
          s.order_id,
          s.order_number,
          s.recipient_name,
          s.shipping_street,
          s.shipping_city,
          s.shipping_country,
          s.shipping_postal_code,
          s.status,
          s.carrier,
          s.tracking_code,
          s.created_at_utc,
          s.dispatched_at_utc,
          s.delivered_at_utc
        FROM shipments.shipments s
        WHERE ($1::varchar IS NULL OR s.status = $1::varchar)
        ORDER BY s.created_at_utc DESC
        LIMIT 100
      `;
      const heads = await db.query<ShipmentHeadSqlRow>(headSql, [status]);
      if (heads.length === 0) {
        return Result.ok([]);
      }

      const shipmentIds = heads.map((h) => h.id);
      const itemsSql = `
        SELECT
          si.shipment_id,
          si.id,
          si.product_id,
          si.sku,
          si.product_name,
          si.quantity
        FROM shipments.shipment_items si
        WHERE si.shipment_id = ANY($1::uuid[])
        ORDER BY si.sku ASC
      `;
      const itemRows = await db.query<ShipmentItemSqlRow>(itemsSql, [shipmentIds]);

      const byShipment = new Map<string, ShipmentItemResponse[]>();
      for (const r of itemRows) {
        const key = r.shipment_id.toLowerCase();
        const list = byShipment.get(key) ?? [];
        list.push({
          id: r.id,
          productId: r.product_id,
          sku: r.sku,
          productName: r.product_name,
          quantity: Number(r.quantity),
        });
        byShipment.set(key, list);
      }

      return Result.ok(
        heads.map((h) => mapShipmentHead(h, byShipment.get(h.id.toLowerCase()) ?? [])),
      );
    },
  };
}

export interface GetShipmentByIdQuery {
  readonly shipmentId: string;
}

export function createGetShipmentByIdQueryHandler(
  db: DbQueryExecutor,
): QueryHandler<GetShipmentByIdQuery, ShipmentResponse> {
  return {
    async handle(query: GetShipmentByIdQuery): Promise<Result<ShipmentResponse>> {
      const headSql = `
        SELECT
          s.id,
          s.shipment_number,
          s.order_id,
          s.order_number,
          s.recipient_name,
          s.shipping_street,
          s.shipping_city,
          s.shipping_country,
          s.shipping_postal_code,
          s.status,
          s.carrier,
          s.tracking_code,
          s.created_at_utc,
          s.dispatched_at_utc,
          s.delivered_at_utc
        FROM shipments.shipments s
        WHERE s.id = $1::uuid
      `;
      const headRows = await db.query<ShipmentHeadSqlRow>(headSql, [query.shipmentId]);
      const head = headRows[0];
      if (!head) {
        return Result.fail<ShipmentResponse>(ShipmentErrors.notFound(query.shipmentId));
      }

      const itemsSql = `
        SELECT
          si.shipment_id,
          si.id,
          si.product_id,
          si.sku,
          si.product_name,
          si.quantity
        FROM shipments.shipment_items si
        WHERE si.shipment_id = $1::uuid
        ORDER BY si.sku ASC
      `;
      const itemRows = await db.query<ShipmentItemSqlRow>(itemsSql, [query.shipmentId]);
      const items: ShipmentItemResponse[] = itemRows.map((r) => ({
        id: r.id,
        productId: r.product_id,
        sku: r.sku,
        productName: r.product_name,
        quantity: Number(r.quantity),
      }));

      return Result.ok(mapShipmentHead(head, items));
    },
  };
}

export function createShipmentDispatchedDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<ShipmentDispatchedDomainEvent> {
  return {
    handlerName: "Shipments.ShipmentDispatchedDomainEventHandler",
    eventType: "Shipments.ShipmentDispatchedDomainEvent",
    async handle(domainEvent: ShipmentDispatchedDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createShipmentDispatchedIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          shipmentId: domainEvent.shipmentId,
          shipmentNumber: domainEvent.shipmentNumber,
          orderId: domainEvent.orderId,
          carrier: domainEvent.carrier,
          trackingCode: domainEvent.trackingCode,
        }),
      );
    },
  };
}

export function createShipmentDeliveredDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<ShipmentDeliveredDomainEvent> {
  return {
    handlerName: "Shipments.ShipmentDeliveredDomainEventHandler",
    eventType: "Shipments.ShipmentDeliveredDomainEvent",
    async handle(domainEvent: ShipmentDeliveredDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createShipmentDeliveredIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          shipmentId: domainEvent.shipmentId,
          shipmentNumber: domainEvent.shipmentNumber,
          orderId: domainEvent.orderId,
          deliveredAtUtc: domainEvent.deliveredAtUtc,
        }),
      );
    },
  };
}

export function createShipmentsOrderStockReservedIntegrationEventHandler(
  handler: CommandHandler<CreateShipmentForOrderCommand, string>,
): IIntegrationEventHandler<OrderStockReservedIntegrationEvent> {
  return {
    handlerTypeName: "OrderStockReservedIntegrationEventHandler",
    async handle(integrationEvent: OrderStockReservedIntegrationEvent): Promise<void> {
      const res = await handler.handle({
        orderId: integrationEvent.orderId,
        orderNumber: integrationEvent.orderNumber,
        recipientName: integrationEvent.recipientName,
        shippingStreet: integrationEvent.shippingStreet,
        shippingCity: integrationEvent.shippingCity,
        shippingCountry: integrationEvent.shippingCountry,
        shippingPostalCode: integrationEvent.shippingPostalCode,
        items: integrationEvent.reservedItems.map((i) => ({
          productId: i.productId,
          sku: i.sku,
          productName: i.productName,
          quantity: i.quantity,
        })),
      });
      if (res.isFailure) {
        throw new OrbitApplicationError("CreateShipmentForOrderCommand", res.error);
      }
    },
  };
}

export function createShipmentsOrderCancelledIntegrationEventHandler(
  handler: CommandHandler<CancelShipmentByOrderCommand, void>,
): IIntegrationEventHandler<OrderCancelledIntegrationEvent> {
  return {
    handlerTypeName: "OrderCancelledIntegrationEventHandler",
    async handle(integrationEvent: OrderCancelledIntegrationEvent): Promise<void> {
      const res = await handler.handle({ orderId: integrationEvent.orderId });
      if (res.isFailure) {
        throw new OrbitApplicationError("CancelShipmentByOrderCommand", res.error);
      }
    },
  };
}
