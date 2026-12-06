import { InventoryDb } from "../database/inventory-db.js";
import { type Clock, isValidUuid, AppError } from "../../../common/kernel.js";
import { type IIntegrationEventHandler } from "../../../common/event-bus/events.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import { StockItem } from "../domain/index.js";
import type { ProductPublishedIntegrationEvent } from "../../catalog/contracts/index.js";

export interface ProvisionStockItemCommand {
  readonly productId: string;
  readonly sku: string;
  readonly productName: string;
  readonly initialQuantity: number;
  readonly reorderThreshold: number;
}

export function validateProvisionStockItem(
  cmd: ProvisionStockItemCommand,
): readonly DomainError[] {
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
}

export class ProvisionStockItemCommandHandler {
  public constructor(
    private readonly deps: {
  db: InventoryDb;
  clock: Clock;
},
  ) {}

  public async handle(command: ProvisionStockItemCommand): Promise<Result<void>> {
    const failures = validateProvisionStockItem(command);
    if (failures.length > 0) {
      return Result.fail<void>(Errors.validation(failures));
    }

    return this.deps.db.runInTransaction(async (tx) => {
      const existing = await tx.getByProductId(command.productId);
      if (existing) {
        return Result.ok();
      }

      const { item, initialMovement } = StockItem.provision({
        productId: command.productId,
        sku: command.sku,
        productName: command.productName,
        initialQuantity: command.initialQuantity,
        reorderThreshold: command.reorderThreshold,
        utcNow: this.deps.clock(),
      });

      await tx.insertStockItem(item);
      if (initialMovement) {
        await tx.insertMovement(initialMovement);
      }
      return Result.ok();
    });
  }
}

export function createProductPublishedIntegrationEventHandler(
  handler: ProvisionStockItemCommandHandler,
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
        throw new AppError("ProvisionStockItemCommand", res.error);
      }
    },
  };
}
