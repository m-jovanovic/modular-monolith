import {
  type Clock,
  type CommandHandler,
  withValidation,
} from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { CatalogErrors, type CatalogUnitOfWork } from "../../../domain/index.js";
import type { DiscontinueProductCommand } from "./command.js";
import { validateDiscontinueProduct } from "./validator.js";

export function createDiscontinueProductCommandHandler(deps: {
  unitOfWork: CatalogUnitOfWork;
  clock: Clock;
}): CommandHandler<DiscontinueProductCommand, void> {
  return withValidation(validateDiscontinueProduct, {
    async handle(command: DiscontinueProductCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async ({ products }) => {
        const product = await products.getById(command.productId);
        if (!product) {
          return Result.fail(CatalogErrors.productNotFound(command.productId));
        }

        const res = product.discontinue(deps.clock.utcNow());
        if (res.isFailure) {
          return res;
        }

        await products.update(product);
        return Result.ok();
      });
    },
  });
}
