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
  InventoryErrors,
  type InventoryUnitOfWork,
  type LowStockDetectedDomainEvent,
  type OrderStockRejectedDomainEvent,
  type OrderStockReservedDomainEvent,
  type ReservedLineSnapshot,
  StockItem,
  StockReservation,
} from "../domain/index.js";
import {
  createLowStockDetectedIntegrationEvent,
  createOrderStockRejectedIntegrationEvent,
  createOrderStockReservedIntegrationEvent,
} from "../integration-events/index.js";

export interface StockItemResponse {
  readonly id: string;
  readonly productId: string;
  readonly sku: string;
  readonly productName: string;
  readonly quantityOnHand: number;
  readonly quantityReserved: number;
  readonly availableQuantity: number;
  readonly reorderThreshold: number;
  readonly isLowStock: boolean;
  readonly isDiscontinued: boolean;
  readonly updatedAtUtc: string;
}

export interface StockMovementResponse {
  readonly id: string;
  readonly productId: string;
  readonly sku: string;
  readonly movementType: string;
  readonly quantityDelta: number;
  readonly reference: string;
  readonly occurredAtUtc: string;
}

export interface ProvisionStockItemCommand {
  readonly productId: string;
  readonly sku: string;
  readonly productName: string;
  readonly initialQuantity: number;
  readonly reorderThreshold: number;
}

export function createProvisionStockItemCommandHandler(deps: {
  unitOfWork: InventoryUnitOfWork;
  clock: Clock;
}): CommandHandler<ProvisionStockItemCommand, void> {
  return withValidation(
    (cmd) => {
      const errs: DomainError[] = [];
      if (!isValidUuid(cmd.productId)) {
        errs.push(Errors.validationItem("ProductId.Invalid", "Valid productId is required."));
      }
      if (!cmd.sku || cmd.sku.trim().length === 0) {
        errs.push(Errors.validationItem("Sku.Invalid", "SKU is required."));
      }
      if (!cmd.productName || cmd.productName.trim().length === 0) {
        errs.push(Errors.validationItem("ProductName.Invalid", "ProductName is required."));
      }
      if (cmd.initialQuantity < 0) {
        errs.push(Errors.validationItem("InitialQuantity.Invalid", "InitialQuantity must be >= 0."));
      }
      if (cmd.reorderThreshold < 0) {
        errs.push(Errors.validationItem("ReorderThreshold.Invalid", "ReorderThreshold must be >= 0."));
      }
      return errs;
    },
    {
      async handle(command: ProvisionStockItemCommand): Promise<Result<void>> {
        return deps.unitOfWork.runInTransaction(async (repo) => {
          const existing = await repo.getByProductId(command.productId);
          if (existing) {
            return Result.ok();
          }

          const { item, initialMovement } = StockItem.provision({
            productId: command.productId,
            sku: command.sku,
            productName: command.productName,
            initialQuantity: command.initialQuantity,
            reorderThreshold: command.reorderThreshold,
            utcNow: deps.clock.utcNow(),
          });

          await repo.insertStockItem(item);
          if (initialMovement) {
            await repo.insertMovement(initialMovement);
          }
          return Result.ok();
        });
      },
    },
  );
}

export interface RestockItemCommand {
  readonly productId: string;
  readonly quantity: number;
  readonly reference: string;
}

export function createRestockItemCommandHandler(deps: {
  unitOfWork: InventoryUnitOfWork;
  clock: Clock;
}): CommandHandler<RestockItemCommand, void> {
  return withValidation(
    (cmd) => {
      const errs: DomainError[] = [];
      if (!isValidUuid(cmd.productId)) {
        errs.push(Errors.validationItem("ProductId.Invalid", "Valid productId is required."));
      }
      if (typeof cmd.quantity !== "number" || !Number.isInteger(cmd.quantity) || cmd.quantity <= 0) {
        errs.push(Errors.validationItem("Quantity.Invalid", "Restock quantity must be > 0."));
      }
      if (typeof cmd.reference !== "string" || cmd.reference.length > 250) {
        errs.push(Errors.validationItem("Reference.Invalid", "Reference must be <= 250 chars."));
      }
      return errs;
    },
    {
      async handle(command: RestockItemCommand): Promise<Result<void>> {
        return deps.unitOfWork.runInTransaction(async (repo) => {
          const locked = await repo.getByProductIdsForUpdate([command.productId]);
          const item = locked.get(command.productId.toLowerCase());
          if (!item) {
            return Result.fail(InventoryErrors.stockItemNotFound(command.productId));
          }

          const res = item.restock(command.quantity, command.reference, deps.clock.utcNow());
          if (res.isFailure) {
            return Result.fail(res.error);
          }

          await repo.updateStockItem(item);
          await repo.insertMovement(res.value);
          return Result.ok();
        });
      },
    },
  );
}

export interface AdjustStockCommand {
  readonly productId: string;
  readonly quantityDelta: number;
  readonly reorderThreshold?: number | null;
  readonly reason: string;
}

export function createAdjustStockCommandHandler(deps: {
  unitOfWork: InventoryUnitOfWork;
  clock: Clock;
}): CommandHandler<AdjustStockCommand, void> {
  return withValidation(
    (cmd) => {
      const errs: DomainError[] = [];
      if (!isValidUuid(cmd.productId)) {
        errs.push(Errors.validationItem("ProductId.Invalid", "Valid productId is required."));
      }
      if (typeof cmd.quantityDelta !== "number" || !Number.isInteger(cmd.quantityDelta)) {
        errs.push(Errors.validationItem("QuantityDelta.Invalid", "QuantityDelta must be an integer."));
      }
      if (typeof cmd.reason !== "string" || cmd.reason.trim().length === 0 || cmd.reason.length > 250) {
        errs.push(Errors.validationItem("Reason.Invalid", "Reason is required (max 250 chars)."));
      }
      return errs;
    },
    {
      async handle(command: AdjustStockCommand): Promise<Result<void>> {
        return deps.unitOfWork.runInTransaction(async (repo) => {
          const locked = await repo.getByProductIdsForUpdate([command.productId]);
          const item = locked.get(command.productId.toLowerCase());
          if (!item) {
            return Result.fail(InventoryErrors.stockItemNotFound(command.productId));
          }

          const res = item.adjust(
            command.quantityDelta,
            command.reorderThreshold,
            command.reason,
            deps.clock.utcNow(),
          );
          if (res.isFailure) {
            return Result.fail(res.error);
          }

          await repo.updateStockItem(item);
          await repo.insertMovement(res.value);
          return Result.ok();
        });
      },
    },
  );
}

export interface ReserveOrderStockLine {
  readonly productId: string;
  readonly sku: string;
  readonly productName: string;
  readonly quantity: number;
}

export interface ReserveOrderStockCommand {
  readonly orderId: string;
  readonly orderNumber: string;
  readonly recipientName: string;
  readonly shippingStreet: string;
  readonly shippingCity: string;
  readonly shippingCountry: string;
  readonly shippingPostalCode: string;
  readonly lines: readonly ReserveOrderStockLine[];
}

export function createReserveOrderStockCommandHandler(deps: {
  unitOfWork: InventoryUnitOfWork;
  clock: Clock;
}): CommandHandler<ReserveOrderStockCommand, void> {
  return {
    async handle(command: ReserveOrderStockCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async (repo) => {
        const existing = await repo.getReservationByOrderId(command.orderId);
        if (existing) {
          return Result.ok();
        }

        const utcNow = deps.clock.utcNow();
        const distinctProductIds = Array.from(
          new Set(command.lines.map((l) => l.productId.toLowerCase())),
        ).sort();

        const lockedItems = await repo.getByProductIdsForUpdate(distinctProductIds);

        const shortages: string[] = [];
        for (const line of command.lines) {
          const stockItem = lockedItems.get(line.productId.toLowerCase());
          if (!stockItem) {
            shortages.push(`SKU '${line.sku}' has not been provisioned in warehouse inventory.`);
            continue;
          }
          if (stockItem.availableQuantity < line.quantity) {
            shortages.push(
              `SKU '${line.sku}' requested ${line.quantity} but only ${stockItem.availableQuantity} available.`,
            );
          }
        }

        if (shortages.length > 0) {
          const rejected = StockReservation.createRejected({
            orderId: command.orderId,
            orderNumber: command.orderNumber,
            recipientName: command.recipientName,
            shippingStreet: command.shippingStreet,
            shippingCity: command.shippingCity,
            shippingCountry: command.shippingCountry,
            shippingPostalCode: command.shippingPostalCode,
            reason: shortages.join(" "),
            utcNow,
          });
          await repo.insertReservation(rejected);
          return Result.ok();
        }

        const reservedSnapshots: ReservedLineSnapshot[] = [];
        for (const line of command.lines) {
          const stockItem = lockedItems.get(line.productId.toLowerCase())!;
          const reserveResult = stockItem.reserve(line.quantity, command.orderNumber, utcNow);
          if (reserveResult.isFailure) {
            return Result.fail(reserveResult.error);
          }
          await repo.updateStockItem(stockItem);
          await repo.insertMovement(reserveResult.value);
          reservedSnapshots.push({
            productId: line.productId,
            sku: stockItem.sku,
            productName: stockItem.productName,
            quantity: line.quantity,
          });
        }

        const reservation = StockReservation.createReserved({
          orderId: command.orderId,
          orderNumber: command.orderNumber,
          recipientName: command.recipientName,
          shippingStreet: command.shippingStreet,
          shippingCity: command.shippingCity,
          shippingCountry: command.shippingCountry,
          shippingPostalCode: command.shippingPostalCode,
          items: reservedSnapshots,
          utcNow,
        });

        await repo.insertReservation(reservation);
        return Result.ok();
      });
    },
  };
}

export interface ReleaseOrderStockCommand {
  readonly orderId: string;
  readonly orderNumber: string;
}

export function createReleaseOrderStockCommandHandler(deps: {
  unitOfWork: InventoryUnitOfWork;
  clock: Clock;
}): CommandHandler<ReleaseOrderStockCommand, void> {
  return {
    async handle(command: ReleaseOrderStockCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async (repo) => {
        const reservation = await repo.getReservationByOrderId(command.orderId);
        if (!reservation || reservation.status !== "Reserved") {
          return Result.ok();
        }

        const utcNow = deps.clock.utcNow();
        const productIds = Array.from(
          new Set(reservation.lines.map((l) => l.productId.toLowerCase())),
        ).sort();
        const lockedItems = await repo.getByProductIdsForUpdate(productIds);

        if (!reservation.markReleased(utcNow)) {
          return Result.ok();
        }

        for (const line of reservation.lines) {
          const stockItem = lockedItems.get(line.productId.toLowerCase());
          if (stockItem) {
            const movement = stockItem.releaseReservation(
              line.quantity,
              command.orderNumber,
              utcNow,
            );
            await repo.updateStockItem(stockItem);
            await repo.insertMovement(movement);
          }
        }

        await repo.updateReservation(reservation);
        return Result.ok();
      });
    },
  };
}

export interface CommitDispatchedStockCommand {
  readonly orderId: string;
  readonly shipmentNumber: string;
}

export function createCommitDispatchedStockCommandHandler(deps: {
  unitOfWork: InventoryUnitOfWork;
  clock: Clock;
}): CommandHandler<CommitDispatchedStockCommand, void> {
  return {
    async handle(command: CommitDispatchedStockCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async (repo) => {
        const reservation = await repo.getReservationByOrderId(command.orderId);
        if (!reservation || reservation.status !== "Reserved") {
          return Result.ok();
        }

        const utcNow = deps.clock.utcNow();
        const productIds = Array.from(
          new Set(reservation.lines.map((l) => l.productId.toLowerCase())),
        ).sort();
        const lockedItems = await repo.getByProductIdsForUpdate(productIds);

        if (!reservation.markCommitted(utcNow)) {
          return Result.ok();
        }

        for (const line of reservation.lines) {
          const stockItem = lockedItems.get(line.productId.toLowerCase());
          if (stockItem) {
            const movement = stockItem.commitDispatch(
              line.quantity,
              command.shipmentNumber,
              utcNow,
            );
            await repo.updateStockItem(stockItem);
            await repo.insertMovement(movement);
          }
        }

        await repo.updateReservation(reservation);
        return Result.ok();
      });
    },
  };
}

export interface MarkStockDiscontinuedCommand {
  readonly productId: string;
}

export function createMarkStockDiscontinuedCommandHandler(deps: {
  unitOfWork: InventoryUnitOfWork;
  clock: Clock;
}): CommandHandler<MarkStockDiscontinuedCommand, void> {
  return {
    async handle(command: MarkStockDiscontinuedCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async (repo) => {
        const locked = await repo.getByProductIdsForUpdate([command.productId]);
        const item = locked.get(command.productId.toLowerCase());
        if (!item) {
          return Result.ok();
        }
        item.markDiscontinued(deps.clock.utcNow());
        await repo.updateStockItem(item);
        return Result.ok();
      });
    },
  };
}

interface StockSqlRow extends Record<string, unknown> {
  id: string;
  product_id: string;
  sku: string;
  product_name: string;
  quantity_on_hand: number | string;
  quantity_reserved: number | string;
  available_quantity: number | string;
  reorder_threshold: number | string;
  is_low_stock: boolean;
  is_discontinued: boolean;
  updated_at_utc: Date | string;
}

function mapStockRow(r: StockSqlRow): StockItemResponse {
  return {
    id: r.id,
    productId: r.product_id,
    sku: r.sku,
    productName: r.product_name,
    quantityOnHand: Number(r.quantity_on_hand),
    quantityReserved: Number(r.quantity_reserved),
    availableQuantity: Number(r.available_quantity),
    reorderThreshold: Number(r.reorder_threshold),
    isLowStock: Boolean(r.is_low_stock),
    isDiscontinued: Boolean(r.is_discontinued),
    updatedAtUtc: new Date(r.updated_at_utc).toISOString(),
  };
}

export interface GetStockItemsQuery {
  readonly lowStockOnly: boolean;
}

export function createGetStockItemsQueryHandler(
  db: DbQueryExecutor,
): QueryHandler<GetStockItemsQuery, readonly StockItemResponse[]> {
  return {
    async handle(query: GetStockItemsQuery): Promise<Result<readonly StockItemResponse[]>> {
      const sql = `
        SELECT
          s.id,
          s.product_id,
          s.sku,
          s.product_name,
          s.quantity_on_hand,
          s.quantity_reserved,
          (s.quantity_on_hand - s.quantity_reserved) AS available_quantity,
          s.reorder_threshold,
          ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued) AS is_low_stock,
          s.is_discontinued,
          s.updated_at_utc
        FROM inventory.stock_items s
        WHERE (NOT $1::boolean OR ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued))
        ORDER BY s.sku ASC
      `;
      const rows = await db.query<StockSqlRow>(sql, [query.lowStockOnly]);
      return Result.ok(rows.map(mapStockRow));
    },
  };
}

export interface GetStockByProductQuery {
  readonly productId: string;
}

export function createGetStockByProductQueryHandler(
  db: DbQueryExecutor,
): QueryHandler<GetStockByProductQuery, StockItemResponse> {
  return {
    async handle(query: GetStockByProductQuery): Promise<Result<StockItemResponse>> {
      const sql = `
        SELECT
          s.id,
          s.product_id,
          s.sku,
          s.product_name,
          s.quantity_on_hand,
          s.quantity_reserved,
          (s.quantity_on_hand - s.quantity_reserved) AS available_quantity,
          s.reorder_threshold,
          ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued) AS is_low_stock,
          s.is_discontinued,
          s.updated_at_utc
        FROM inventory.stock_items s
        WHERE s.product_id = $1::uuid
      `;
      const rows = await db.query<StockSqlRow>(sql, [query.productId]);
      const row = rows[0];
      if (!row) {
        return Result.fail<StockItemResponse>(InventoryErrors.stockItemNotFound(query.productId));
      }
      return Result.ok(mapStockRow(row));
    },
  };
}

export interface GetStockMovementsQuery {
  readonly productId?: string | null;
  readonly limit?: number;
}

interface MovementSqlRow extends Record<string, unknown> {
  id: string;
  product_id: string;
  sku: string;
  movement_type: string;
  quantity_delta: number | string;
  reference: string;
  occurred_at_utc: Date | string;
}

export function createGetStockMovementsQueryHandler(
  db: DbQueryExecutor,
): QueryHandler<GetStockMovementsQuery, readonly StockMovementResponse[]> {
  return {
    async handle(
      query: GetStockMovementsQuery,
    ): Promise<Result<readonly StockMovementResponse[]>> {
      const limit = Math.min(200, Math.max(1, Math.trunc(query.limit ?? 50)));
      const productId =
        query.productId && query.productId.trim().length > 0 ? query.productId.trim() : null;
      if (productId !== null && !isValidUuid(productId)) {
        return Result.fail<readonly StockMovementResponse[]>(
          Errors.validation([
            Errors.validationItem("ProductId.Invalid", "productId must be a valid UUID."),
          ]),
        );
      }

      const sql = `
        SELECT
          m.id,
          m.product_id,
          m.sku,
          m.movement_type,
          m.quantity_delta,
          m.reference,
          m.occurred_at_utc
        FROM inventory.stock_movements m
        WHERE ($1::uuid IS NULL OR m.product_id = $1::uuid)
        ORDER BY m.occurred_at_utc DESC
        LIMIT $2
      `;
      const rows = await db.query<MovementSqlRow>(sql, [productId, limit]);
      return Result.ok(
        rows.map((m) => ({
          id: m.id,
          productId: m.product_id,
          sku: m.sku,
          movementType: m.movement_type,
          quantityDelta: Number(m.quantity_delta),
          reference: m.reference,
          occurredAtUtc: new Date(m.occurred_at_utc).toISOString(),
        })),
      );
    },
  };
}

export function createOrderStockReservedDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<OrderStockReservedDomainEvent> {
  return {
    handlerName: "Inventory.OrderStockReservedDomainEventHandler",
    eventType: "Inventory.OrderStockReservedDomainEvent",
    async handle(domainEvent: OrderStockReservedDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createOrderStockReservedIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          orderId: domainEvent.orderId,
          orderNumber: domainEvent.orderNumber,
          recipientName: domainEvent.recipientName,
          shippingStreet: domainEvent.shippingStreet,
          shippingCity: domainEvent.shippingCity,
          shippingCountry: domainEvent.shippingCountry,
          shippingPostalCode: domainEvent.shippingPostalCode,
          reservedItems: domainEvent.reservedItems.map((i) => ({
            productId: i.productId,
            sku: i.sku,
            productName: i.productName,
            quantity: i.quantity,
          })),
        }),
      );
    },
  };
}

export function createOrderStockRejectedDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<OrderStockRejectedDomainEvent> {
  return {
    handlerName: "Inventory.OrderStockRejectedDomainEventHandler",
    eventType: "Inventory.OrderStockRejectedDomainEvent",
    async handle(domainEvent: OrderStockRejectedDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createOrderStockRejectedIntegrationEvent({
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

export function createLowStockDetectedDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<LowStockDetectedDomainEvent> {
  return {
    handlerName: "Inventory.LowStockDetectedDomainEventHandler",
    eventType: "Inventory.LowStockDetectedDomainEvent",
    async handle(domainEvent: LowStockDetectedDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createLowStockDetectedIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          productId: domainEvent.productId,
          sku: domainEvent.sku,
          productName: domainEvent.productName,
          availableQuantity: domainEvent.availableQuantity,
          reorderThreshold: domainEvent.reorderThreshold,
        }),
      );
    },
  };
}

export function createProductPublishedIntegrationEventHandler(
  handler: CommandHandler<ProvisionStockItemCommand, void>,
): IIntegrationEventHandler<ProductPublishedIntegrationEvent> {
  return {
    handlerTypeName: "ProductPublishedIntegrationEventHandler",
    async handle(integrationEvent: ProductPublishedIntegrationEvent): Promise<void> {
      const res = await handler.handle({
        productId: integrationEvent.productId,
        sku: integrationEvent.sku,
        productName: integrationEvent.name,
        initialQuantity: integrationEvent.initialStockQuantity,
        reorderThreshold: integrationEvent.reorderThreshold,
      });
      if (res.isFailure) {
        throw new OrbitApplicationError("ProvisionStockItemCommand", res.error);
      }
    },
  };
}

export function createProductDiscontinuedIntegrationEventHandler(
  handler: CommandHandler<MarkStockDiscontinuedCommand, void>,
): IIntegrationEventHandler<ProductDiscontinuedIntegrationEvent> {
  return {
    handlerTypeName: "ProductDiscontinuedIntegrationEventHandler",
    async handle(integrationEvent: ProductDiscontinuedIntegrationEvent): Promise<void> {
      const res = await handler.handle({ productId: integrationEvent.productId });
      if (res.isFailure) {
        throw new OrbitApplicationError("MarkStockDiscontinuedCommand", res.error);
      }
    },
  };
}

export function createOrderPlacedIntegrationEventHandler(
  handler: CommandHandler<ReserveOrderStockCommand, void>,
): IIntegrationEventHandler<OrderPlacedIntegrationEvent> {
  return {
    handlerTypeName: "OrderPlacedIntegrationEventHandler",
    async handle(integrationEvent: OrderPlacedIntegrationEvent): Promise<void> {
      const res = await handler.handle({
        orderId: integrationEvent.orderId,
        orderNumber: integrationEvent.orderNumber,
        recipientName: integrationEvent.customerName,
        shippingStreet: integrationEvent.shippingStreet,
        shippingCity: integrationEvent.shippingCity,
        shippingCountry: integrationEvent.shippingCountry,
        shippingPostalCode: integrationEvent.shippingPostalCode,
        lines: integrationEvent.items.map((i) => ({
          productId: i.productId,
          sku: i.sku,
          productName: i.productName,
          quantity: i.quantity,
        })),
      });
      if (res.isFailure) {
        throw new OrbitApplicationError("ReserveOrderStockCommand", res.error);
      }
    },
  };
}

export function createInventoryOrderCancelledIntegrationEventHandler(
  handler: CommandHandler<ReleaseOrderStockCommand, void>,
): IIntegrationEventHandler<OrderCancelledIntegrationEvent> {
  return {
    handlerTypeName: "OrderCancelledIntegrationEventHandler",
    async handle(integrationEvent: OrderCancelledIntegrationEvent): Promise<void> {
      const res = await handler.handle({
        orderId: integrationEvent.orderId,
        orderNumber: integrationEvent.orderNumber,
      });
      if (res.isFailure) {
        throw new OrbitApplicationError("ReleaseOrderStockCommand", res.error);
      }
    },
  };
}

export function createInventoryShipmentDispatchedIntegrationEventHandler(
  handler: CommandHandler<CommitDispatchedStockCommand, void>,
): IIntegrationEventHandler<ShipmentDispatchedIntegrationEvent> {
  return {
    handlerTypeName: "ShipmentDispatchedIntegrationEventHandler",
    async handle(integrationEvent: ShipmentDispatchedIntegrationEvent): Promise<void> {
      const res = await handler.handle({
        orderId: integrationEvent.orderId,
        shipmentNumber: integrationEvent.shipmentNumber,
      });
      if (res.isFailure) {
        throw new OrbitApplicationError("CommitDispatchedStockCommand", res.error);
      }
    },
  };
}
