import { CatalogDb } from "../database/catalog-db.js";
import { type Clock, type DomainEventHandler, Validator } from "../../../common/kernel.js";
import { type IEventBus, publishAs } from "../../../common/event-bus/events.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import { type ProductPublishedDomainEvent } from "../domain/index.js";
import { createProductPublishedIntegrationEvent } from "../contracts/product-published-integration-event.js";
import type { Hono } from "hono";
import { type AppHttpEnv, noContent, requirePermission, uuidParam } from "../../../common/web/api-results.js";
import { CATALOG_MODIFY_PERMISSION } from "./permissions.js";

export interface PublishProductCommand {
  readonly productId: string;
}

export function validatePublishProduct(cmd: PublishProductCommand): readonly DomainError[] {
  const v = new Validator();
  v.notEmptyUuid("ProductId", cmd.productId);
  return v.errors;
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

    return this.deps.db.changeProduct(command.productId, (product) =>
      product.publish(this.deps.clock()),
    );
  }
}

export function createProductPublishedDomainEventHandler(deps: { eventBus: IEventBus }): DomainEventHandler<ProductPublishedDomainEvent> {
  return publishAs(deps.eventBus, "Catalog.ProductPublishedDomainEvent", (domainEvent) =>
    createProductPublishedIntegrationEvent({
      id: domainEvent.id,
      occurredOnUtc: domainEvent.occurredOnUtc,
      productId: domainEvent.productId,
      sku: domainEvent.sku,
      name: domainEvent.name,
      unitPrice: domainEvent.unitPrice,
      currency: domainEvent.currency,
    }),
  );
}

export function registerPublishProductEndpoint(
  router: Hono<AppHttpEnv>,
  deps: {
    readonly publishProductHandler: PublishProductCommandHandler;
  },
): void {
  router.post(
    "/api/catalog/products/:id/publish",
    requirePermission(CATALOG_MODIFY_PERMISSION),
    uuidParam("id"),
    async (c) => {
      const id = c.req.param("id");
      const result = await deps.publishProductHandler.handle({ productId: id });
      return noContent(c, result);
    },
  );
}
