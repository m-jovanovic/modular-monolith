import { CatalogDb } from "../database/catalog-db.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import { SLUG_OR_SKU_REGEX } from "./validation.js";
import { type Clock } from "../../../common/application/index.js";
import { CatalogErrors, Category } from "../domain/index.js";
import type { Hono } from "hono";
import { type OrbitHttpEnv, parseJsonBody, requirePermission, resultProblemResponse } from "../../../common/presentation/index.js";
import { CATALOG_MODIFY_PERMISSION } from "./permissions.js";

export interface CreateCategoryCommand {
  readonly slug: string;
  readonly name: string;
  readonly description: string;
}

export function validateCreateCategory(cmd: CreateCategoryCommand): readonly DomainError[] {
  const errors: DomainError[] = [];
  if (
    typeof cmd.slug !== "string" ||
    cmd.slug.trim().length === 0 ||
    cmd.slug.length > 80 ||
    !SLUG_OR_SKU_REGEX.test(cmd.slug)
  ) {
    errors.push(
      Errors.validationItem(
        "Slug.Invalid",
        "Category slug is required, max 80 chars, and may only contain alphanumeric characters and hyphens.",
      ),
    );
  }
  if (typeof cmd.name !== "string" || cmd.name.trim().length === 0 || cmd.name.length > 120) {
    errors.push(
      Errors.validationItem("Name.Invalid", "Category name is required and must be <= 120 characters."),
    );
  }
  if (typeof cmd.description !== "string" || cmd.description.length > 500) {
    errors.push(
      Errors.validationItem("Description.Invalid", "Category description must be <= 500 characters."),
    );
  }
  return errors;
}

export class CreateCategoryCommandHandler {
  public constructor(
    private readonly deps: {
  db: CatalogDb;
  clock: Clock;
},
  ) {}

  public async handle(command: CreateCategoryCommand): Promise<Result<string>> {
    const failures = validateCreateCategory(command);
    if (failures.length > 0) {
      return Result.fail<string>(Errors.validation(failures));
    }

    const slug = command.slug.trim().toLowerCase();
    return this.deps.db.runInTransaction(async ({ categories }) => {
      if (await categories.existsBySlug(slug)) {
        return Result.fail<string>(CatalogErrors.categorySlugAlreadyExists);
      }

      const catResult = Category.create({
        slug,
        name: command.name,
        description: command.description,
        createdAtUtc: this.deps.clock.utcNow(),
      });
      if (catResult.isFailure) {
        return Result.fail<string>(catResult.error);
      }

      await categories.insert(catResult.value);
      return Result.ok(catResult.value.id);
    });
  }
}

export function registerCreateCategoryEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly createCategoryHandler: CreateCategoryCommandHandler;
  },
): void {
  router.post("/api/catalog/categories", requirePermission(CATALOG_MODIFY_PERMISSION), async (c) => {
    const bodyResult = await parseJsonBody<{
      slug?: string;
      name?: string;
      description?: string | null;
    }>(c);
    if (bodyResult.isFailure) {
      return resultProblemResponse(c, bodyResult);
    }

    const result = await deps.createCategoryHandler.handle({
      slug: bodyResult.value.slug ?? "",
      name: bodyResult.value.name ?? "",
      description: bodyResult.value.description ?? "",
    });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }

    return c.json({ categoryId: result.value }, 201, {
      Location: `/api/catalog/categories/${result.value}`,
    });
  });
}
