import type { Hono } from "hono";
import { type CommandHandler, isValidUuid } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  parseJsonBody,
  requirePermission,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { ChangeUserRoleCommand } from "../../application/index.js";
import { USERS_MODIFY_PERMISSION } from "../permissions.js";

export function registerChangeUserRoleEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly changeRoleHandler: CommandHandler<ChangeUserRoleCommand, void>;
  },
): void {
  router.put("/api/users/:id/role", requirePermission(USERS_MODIFY_PERMISSION), async (c) => {
    const id = c.req.param("id");
    if (!isValidUuid(id)) {
      return c.body(null, 404);
    }

    const bodyResult = await parseJsonBody<{ roleName?: string }>(c);
    if (bodyResult.isFailure) {
      return resultProblemResponse(c, bodyResult);
    }

    const result = await deps.changeRoleHandler.handle({
      userId: id,
      roleName: bodyResult.value.roleName ?? "",
    });

    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.body(null, 204);
  });
}
