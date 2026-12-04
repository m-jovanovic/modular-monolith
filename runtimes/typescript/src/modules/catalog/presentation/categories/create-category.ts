import type { Hono } from "hono";
import type { CommandHandler } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  parseJsonBody,
  requirePermission,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { CreateCategoryCommand } from "../../application/index.js";
import { CATALOG_MODIFY_PERMISSION } from "../permissions.js";

export function registerCreateCategoryEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly createCategoryHandler: CommandHandler<CreateCategoryCommand, string>;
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
