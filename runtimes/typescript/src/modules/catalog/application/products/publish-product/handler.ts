import {
  type Clock,
  type CommandHandler,
  withValidation,
} from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { CatalogErrors, type CatalogUnitOfWork } from "../../../domain/index.js";
import type { PublishProductCommand } from "./command.js";
import { validatePublishProduct } from "./validator.js";

export function createPublishProductCommandHandler(deps: {
  unitOfWork: CatalogUnitOfWork;
  clock: Clock;
}): CommandHandler<PublishProductCommand, void> {
  return withValidation(validatePublishProduct, {
    async handle(command: PublishProductCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async ({ products }) => {
        const product = await products.getById(command.productId);
        if (!product) {
          return Result.fail(CatalogErrors.productNotFound(command.productId));
        }

        const res = product.publish(deps.clock.utcNow());
        if (res.isFailure) {
          return res;
        }

        await products.update(product);
        return Result.ok();
      });
    },
  });
}
