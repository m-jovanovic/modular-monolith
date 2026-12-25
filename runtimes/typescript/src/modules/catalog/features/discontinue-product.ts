import { CatalogDb } from "../database/catalog-db.js";
import { type Clock, type DomainEventHandler, Validator } from "../../../common/kernel.js";
import { type IEventBus, publishAs } from "../../../common/event-bus/events.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import { type ProductDiscontinuedDomainEvent } from "../domain/index.js";
import { createProductDiscontinuedIntegrationEvent } from "../contracts/product-discontinued-integration-event.js";
import type { Hono } from "hono";
import { type AppHttpEnv, noContent, requirePermission, uuidParam } from "../../../common/web/api-results.js";
import { CATALOG_MODIFY_PERMISSION } from "./permissions.js";

export interface DiscontinueProductCommand {
  readonly productId: string;
}

export function validateDiscontinueProduct(cmd: DiscontinueProductCommand): readonly DomainError[] {
  const v = new Validator();
  v.notEmptyUuid("ProductId", cmd.productId);
  return v.errors;
}

export class DiscontinueProductCommandHandler {
  public constructor(
    private readonly deps: {
      db: CatalogDb;
      clock: Clock;
    },
  ) {}

  public async handle(command: DiscontinueProductCommand): Promise<Result<void>> {
    const failures = validateDiscontinueProduct(command);
    if (failures.length > 0) {
      return Result.fail<void>(Errors.validation(failures));
    }

    return this.deps.db.changeProduct(command.productId, (product) =>
      product.discontinue(this.deps.clock()),
    );
  }
}

export function createProductDiscontinuedDomainEventHandler(deps: { eventBus: IEventBus }): DomainEventHandler<ProductDiscontinuedDomainEvent> {
  return publishAs(deps.eventBus, "Catalog.ProductDiscontinuedDomainEvent", (domainEvent) =>
    createProductDiscontinuedIntegrationEvent({
      id: domainEvent.id,
      occurredOnUtc: domainEvent.occurredOnUtc,
      productId: domainEvent.productId,
      sku: domainEvent.sku,
    }),
  );
}

export function registerDiscontinueProductEndpoint(
  router: Hono<AppHttpEnv>,
  deps: {
    readonly discontinueProductHandler: DiscontinueProductCommandHandler;
  },
): void {
  router.post(
    "/api/catalog/products/:id/discontinue",
    requirePermission(CATALOG_MODIFY_PERMISSION),
    uuidParam("id"),
    async (c) => {
      const id = c.req.param("id");
      const result = await deps.discontinueProductHandler.handle({ productId: id });
      return noContent(c, result);
    },
  );
}
