import {
  type Clock,
  type CommandHandler,
  withValidation,
} from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { CatalogErrors, type CatalogUnitOfWork, Category } from "../../../domain/index.js";
import type { CreateCategoryCommand } from "./command.js";
import { validateCreateCategory } from "./validator.js";

export function createCreateCategoryCommandHandler(deps: {
  unitOfWork: CatalogUnitOfWork;
  clock: Clock;
}): CommandHandler<CreateCategoryCommand, string> {
  return withValidation(validateCreateCategory, {
    async handle(command: CreateCategoryCommand): Promise<Result<string>> {
      const slug = command.slug.trim().toLowerCase();
      return deps.unitOfWork.runInTransaction(async ({ categories }) => {
        if (await categories.existsBySlug(slug)) {
          return Result.fail<string>(CatalogErrors.categorySlugAlreadyExists);
        }

        const catResult = Category.create({
          slug,
          name: command.name,
          description: command.description,
          createdAtUtc: deps.clock.utcNow(),
        });
        if (catResult.isFailure) {
          return Result.fail<string>(catResult.error);
        }

        await categories.insert(catResult.value);
        return Result.ok(catResult.value.id);
      });
    },
  });
}
