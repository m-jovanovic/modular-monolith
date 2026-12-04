import {
  type Clock,
  type CommandHandler,
  withValidation,
} from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { CatalogErrors, type CatalogUnitOfWork } from "../../../domain/index.js";
import type { UpdateProductDetailsCommand } from "./command.js";
import { validateUpdateProductDetails } from "./validator.js";

export function createUpdateProductDetailsCommandHandler(deps: {
  unitOfWork: CatalogUnitOfWork;
  clock: Clock;
}): CommandHandler<UpdateProductDetailsCommand, void> {
  return withValidation(validateUpdateProductDetails, {
    async handle(command: UpdateProductDetailsCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async ({ products }) => {
        const product = await products.getById(command.productId);
        if (!product) {
          return Result.fail(CatalogErrors.productNotFound(command.productId));
        }

        const res = product.updateDetails(
          command.name,
          command.description,
          command.weightGrams,
          deps.clock.utcNow(),
        );
        if (res.isFailure) {
          return res;
        }

        await products.update(product);
        return Result.ok();
      });
    },
  });
}
