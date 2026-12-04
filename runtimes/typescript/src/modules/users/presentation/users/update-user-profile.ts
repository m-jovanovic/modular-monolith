import type { Hono } from "hono";
import { type CommandHandler, isValidUuid } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  parseJsonBody,
  requirePermission,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { UpdateUserProfileCommand } from "../../application/index.js";
import { USERS_READ_PERMISSION } from "../permissions.js";

export function registerUpdateUserProfileEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly updateProfileHandler: CommandHandler<UpdateUserProfileCommand, void>;
  },
): void {
  router.put("/api/users/me/profile", requirePermission(USERS_READ_PERMISSION), async (c) => {
    const principal = c.get("principal");
    if (!principal || !isValidUuid(principal.userId)) {
      return c.body(null, 401);
    }

    const bodyResult = await parseJsonBody<{
      firstName?: string;
      lastName?: string;
    }>(c);
    if (bodyResult.isFailure) {
      return resultProblemResponse(c, bodyResult);
    }

    const result = await deps.updateProfileHandler.handle({
      userId: principal.userId,
      firstName: bodyResult.value.firstName ?? "",
      lastName: bodyResult.value.lastName ?? "",
    });

    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.body(null, 204);
  });
}
