import { CatalogDb } from "../database/catalog-db.js";
import { type Clock, type DomainEventHandler, isValidUuid } from "../../../common/kernel.js";
import { type IEventBus } from "../../../common/event-bus/events.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import { CatalogErrors, type ProductPriceUpdatedDomainEvent } from "../domain/index.js";
import { createProductPriceUpdatedIntegrationEvent } from "../contracts/product-price-updated-integration-event.js";
import type { Hono } from "hono";
import { type AppHttpEnv, parseJsonBody, requirePermission, resultProblemResponse } from "../../../common/web/api-results.js";
import { CATALOG_MODIFY_PERMISSION } from "./permissions.js";

export interface UpdateProductPriceCommand {
  readonly productId: string;
  readonly unitPrice: number;
}

export function validateUpdateProductPrice(
  cmd: UpdateProductPriceCommand,
): readonly DomainError[] {
  const errs: DomainError[] = [];
  if (!isValidUuid(cmd.productId)) {
    errs.push(Errors.validationItem("ProductId.Invalid", "Valid productId is required."));
  }
  if (typeof cmd.unitPrice !== "number" || !Number.isFinite(cmd.unitPrice) || cmd.unitPrice <= 0) {
    errs.push(Errors.validationItem("UnitPrice.Invalid", "Unit price must be > 0."));
  }
  return errs;
}

export class UpdateProductPriceCommandHandler {
  public constructor(
    private readonly deps: {
  db: CatalogDb;
  clock: Clock;
},
  ) {}

  public async handle(command: UpdateProductPriceCommand): Promise<Result<void>> {
    const failures = validateUpdateProductPrice(command);
    if (failures.length > 0) {
      return Result.fail<void>(Errors.validation(failures));
    }

    return this.deps.db.runInTransaction(async (tx) => {
      const product = await tx.getProduct(command.productId);
      if (!product) {
        return Result.fail(CatalogErrors.productNotFound(command.productId));
      }

      const res = product.updatePrice(command.unitPrice, this.deps.clock());
      if (res.isFailure) {
        return res;
      }

      await tx.updateProduct(product);
      return Result.ok();
    });
  }
}

export function createProductPriceUpdatedDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<ProductPriceUpdatedDomainEvent> {
  return {
    handlerName: "Catalog.ProductPriceUpdatedDomainEventHandler",
    eventType: "Catalog.ProductPriceUpdatedDomainEvent",
    async handle(domainEvent: ProductPriceUpdatedDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createProductPriceUpdatedIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          productId: domainEvent.productId,
          sku: domainEvent.sku,
          previousUnitPrice: domainEvent.previousUnitPrice,
          newUnitPrice: domainEvent.newUnitPrice,
          currency: domainEvent.currency,
        }),
      );
    },
  };
}

export function registerUpdateProductPriceEndpoint(
  router: Hono<AppHttpEnv>,
  deps: {
    readonly updateProductPriceHandler: UpdateProductPriceCommandHandler;
  },
): void {
  router.put(
    "/api/catalog/products/:id/price",
    requirePermission(CATALOG_MODIFY_PERMISSION),
    async (c) => {
      const id = c.req.param("id");
      if (!isValidUuid(id)) {
        return c.body(null, 404);
      }

      const bodyResult = await parseJsonBody<{ unitPrice?: number }>(c);
      if (bodyResult.isFailure) {
        return resultProblemResponse(c, bodyResult);
      }

      const result = await deps.updateProductPriceHandler.handle({
        productId: id,
        unitPrice:
          typeof bodyResult.value.unitPrice === "number"
            ? bodyResult.value.unitPrice
            : Number(bodyResult.value.unitPrice),
      });

      if (result.isFailure) {
        return resultProblemResponse(c, result);
      }
      return c.body(null, 204);
    },
  );
}
