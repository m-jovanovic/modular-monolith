import { CatalogDb } from "../database/catalog-db.js";
import { type Clock, type DomainEventHandler, type IEventBus, isValidUuid } from "../../../common/application/index.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import { CatalogErrors, type ProductPublishedDomainEvent } from "../domain/index.js";
import { createProductPublishedIntegrationEvent } from "../contracts/product-published-integration-event.js";
import type { Hono } from "hono";
import { type OrbitHttpEnv, requirePermission, resultProblemResponse } from "../../../common/presentation/index.js";
import { CATALOG_MODIFY_PERMISSION } from "./permissions.js";

export interface PublishProductCommand {
  readonly productId: string;
}

export function validatePublishProduct(cmd: PublishProductCommand): readonly DomainError[] {
  return isValidUuid(cmd.productId)
    ? []
    : [Errors.validationItem("ProductId.Invalid", "Valid productId is required.")];
}

export class PublishProductCommandHandler {
  public constructor(
    private readonly deps: {
  db: CatalogDb;
  clock: Clock;
},
  ) {}

  public async handle(command: PublishProductCommand): Promise<Result<void>> {
    const failures = validatePublishProduct(command);
    if (failures.length > 0) {
      return Result.fail<void>(Errors.validation(failures));
    }

    return this.deps.db.runInTransaction(async ({ products }) => {
      const product = await products.getById(command.productId);
      if (!product) {
        return Result.fail(CatalogErrors.productNotFound(command.productId));
      }

      const res = product.publish(this.deps.clock.utcNow());
      if (res.isFailure) {
        return res;
      }

      await products.update(product);
      return Result.ok();
    });
  }
}

export function createProductPublishedDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<ProductPublishedDomainEvent> {
  return {
    handlerName: "Catalog.ProductPublishedDomainEventHandler",
    eventType: "Catalog.ProductPublishedDomainEvent",
    async handle(domainEvent: ProductPublishedDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createProductPublishedIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          productId: domainEvent.productId,
          sku: domainEvent.sku,
          name: domainEvent.name,
          unitPrice: domainEvent.unitPrice,
          currency: domainEvent.currency,
          initialStockQuantity: domainEvent.initialStockQuantity,
          reorderThreshold: domainEvent.reorderThreshold,
        }),
      );
    },
  };
}

export function registerPublishProductEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly publishProductHandler: PublishProductCommandHandler;
  },
): void {
  router.post(
    "/api/catalog/products/:id/publish",
    requirePermission(CATALOG_MODIFY_PERMISSION),
    async (c) => {
      const id = c.req.param("id");
      if (!isValidUuid(id)) {
        return c.body(null, 404);
      }

      const result = await deps.publishProductHandler.handle({ productId: id });
      if (result.isFailure) {
        return resultProblemResponse(c, result);
      }
      return c.body(null, 204);
    },
  );
}
