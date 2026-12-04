import type { Hono } from "hono";
import type { CommandHandler } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  parseJsonBody,
  problemResponse,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { RegisterUserCommand } from "../../application/index.js";
import { UserErrors } from "../../domain/index.js";

export function registerRegisterUserEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly isOidcMode: boolean;
    readonly registerUserHandler: CommandHandler<RegisterUserCommand, string>;
  },
): void {
  router.post("/api/users/register", async (c) => {
    if (deps.isOidcMode) {
      return problemResponse(c, UserErrors.localAuthDisabledRegister);
    }

    const bodyResult = await parseJsonBody<{
      email?: string;
      password?: string;
      firstName?: string;
      lastName?: string;
    }>(c);
    if (bodyResult.isFailure) {
      return resultProblemResponse(c, bodyResult);
    }

    const result = await deps.registerUserHandler.handle({
      email: bodyResult.value.email ?? "",
      password: bodyResult.value.password ?? "",
      firstName: bodyResult.value.firstName ?? "",
      lastName: bodyResult.value.lastName ?? "",
    });

    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }

    return c.json({ userId: result.value }, 201, {
      Location: `/api/users/${result.value}`,
    });
  });
}
