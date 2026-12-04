import {
  type Clock,
  type CommandHandler,
  withValidation,
} from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { CatalogErrors, type CatalogUnitOfWork, Product } from "../../../domain/index.js";
import type { CreateProductCommand } from "./command.js";
import { validateCreateProduct } from "./validator.js";

export function createCreateProductCommandHandler(deps: {
  unitOfWork: CatalogUnitOfWork;
  clock: Clock;
}): CommandHandler<CreateProductCommand, string> {
  return withValidation(validateCreateProduct, {
    async handle(command: CreateProductCommand): Promise<Result<string>> {
      const normalizedSku = command.sku.trim().toUpperCase();
      return deps.unitOfWork.runInTransaction(async ({ categories, products }) => {
        const category = await categories.getById(command.categoryId);
        if (!category) {
          return Result.fail<string>(CatalogErrors.categoryNotFound(command.categoryId));
        }

        if (await products.existsBySku(normalizedSku)) {
          return Result.fail<string>(CatalogErrors.duplicateSku(normalizedSku));
        }

        const now = deps.clock.utcNow();
        const draftResult = Product.createDraft({
          categoryId: command.categoryId,
          sku: normalizedSku,
          name: command.name,
          description: command.description,
          unitPrice: command.unitPrice,
          currency: command.currency,
          weightGrams: command.weightGrams,
          initialStockQuantity: command.initialStockQuantity,
          reorderThreshold: command.reorderThreshold,
          createdAtUtc: now,
        });

        if (draftResult.isFailure) {
          return Result.fail<string>(draftResult.error);
        }

        const product = draftResult.value;
        if (command.publishImmediately) {
          const pubResult = product.publish(now);
          if (pubResult.isFailure) {
            return Result.fail<string>(pubResult.error);
          }
        }

        await products.insert(product);
        return Result.ok(product.id);
      });
    },
  });
}
