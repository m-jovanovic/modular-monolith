import {
  type Clock,
  type CommandHandler,
  withValidation,
} from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { CatalogErrors, type CatalogUnitOfWork } from "../../../domain/index.js";
import type { UpdateProductPriceCommand } from "./command.js";
import { validateUpdateProductPrice } from "./validator.js";

export function createUpdateProductPriceCommandHandler(deps: {
  unitOfWork: CatalogUnitOfWork;
  clock: Clock;
}): CommandHandler<UpdateProductPriceCommand, void> {
  return withValidation(validateUpdateProductPrice, {
    async handle(command: UpdateProductPriceCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async ({ products }) => {
        const product = await products.getById(command.productId);
        if (!product) {
          return Result.fail(CatalogErrors.productNotFound(command.productId));
        }

        const res = product.updatePrice(command.unitPrice, deps.clock.utcNow());
        if (res.isFailure) {
          return res;
        }

        await products.update(product);
        return Result.ok();
      });
    },
  });
}
