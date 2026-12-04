import type { Hono } from "hono";
import { type QueryHandler, isValidUuid } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  requirePermission,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { GetUserQuery, UserResponse } from "../../application/index.js";
import { USERS_READ_PERMISSION } from "../permissions.js";

export function registerGetCurrentUserEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly getUserHandler: QueryHandler<GetUserQuery, UserResponse>;
  },
): void {
  router.get("/api/users/me", requirePermission(USERS_READ_PERMISSION), async (c) => {
    const principal = c.get("principal");
    if (!principal || !isValidUuid(principal.userId)) {
      return c.body(null, 401);
    }

    const result = await deps.getUserHandler.handle({ userId: principal.userId });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });
}
