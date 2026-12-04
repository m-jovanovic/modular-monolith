import type { Hono } from "hono";
import type { CommandHandler } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  parseJsonBody,
  problemResponse,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { AuthTokenResponse, LoginUserCommand } from "../../application/index.js";
import { UserErrors } from "../../domain/index.js";

export function registerLoginUserEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly isOidcMode: boolean;
    readonly loginUserHandler: CommandHandler<LoginUserCommand, AuthTokenResponse>;
  },
): void {
  router.post("/api/users/login", async (c) => {
    if (deps.isOidcMode) {
      return problemResponse(c, UserErrors.localAuthDisabledLogin);
    }

    const bodyResult = await parseJsonBody<{
      email?: string;
      password?: string;
    }>(c);
    if (bodyResult.isFailure) {
      return resultProblemResponse(c, bodyResult);
    }

    const result = await deps.loginUserHandler.handle({
      email: bodyResult.value.email ?? "",
      password: bodyResult.value.password ?? "",
    });

    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }

    return c.json(result.value, 200);
  });
}
