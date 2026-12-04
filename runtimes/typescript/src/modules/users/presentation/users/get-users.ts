import type { Hono } from "hono";
import type { QueryHandler } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  requirePermission,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { GetUsersQuery, UserResponse } from "../../application/index.js";
import { USERS_MODIFY_PERMISSION } from "../permissions.js";

export function registerGetUsersEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly getUsersHandler: QueryHandler<GetUsersQuery, readonly UserResponse[]>;
  },
): void {
  router.get("/api/users", requirePermission(USERS_MODIFY_PERMISSION), async (c) => {
    const result = await deps.getUsersHandler.handle({});
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });
}
