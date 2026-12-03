import { Hono } from "hono";
import {
  type CommandHandler,
  type QueryHandler,
  isValidUuid,
} from "../../../common/application/index.js";
import { Errors } from "../../../common/domain/index.js";
import {
  type OrbitHttpEnv,
  parseJsonBody,
  problemResponse,
  requirePermission,
  resultProblemResponse,
} from "../../../common/presentation/index.js";
import type {
  AuthTokenResponse,
  ChangeUserRoleCommand,
  GetUserQuery,
  GetUsersQuery,
  LoginUserCommand,
  RegisterUserCommand,
  UpdateUserProfileCommand,
  UserResponse,
} from "../application/index.js";

const LOCAL_AUTH_DISABLED_REGISTER = Errors.problem(
  "Users.LocalAuthDisabled",
  "Local password registration is disabled when Authentication:Mode is set to 'Oidc'. Authenticate via your configured Identity Provider.",
);

const LOCAL_AUTH_DISABLED_LOGIN = Errors.problem(
  "Users.LocalAuthDisabled",
  "Local password login is disabled when Authentication:Mode is set to 'Oidc'. Obtain a bearer token from your configured Identity Provider.",
);

export interface UsersEndpointsDeps {
  readonly isOidcMode: boolean;
  readonly registerUserHandler: CommandHandler<RegisterUserCommand, string>;
  readonly loginUserHandler: CommandHandler<LoginUserCommand, AuthTokenResponse>;
  readonly getUserHandler: QueryHandler<GetUserQuery, UserResponse>;
  readonly getUsersHandler: QueryHandler<GetUsersQuery, readonly UserResponse[]>;
  readonly updateProfileHandler: CommandHandler<UpdateUserProfileCommand, void>;
  readonly changeRoleHandler: CommandHandler<ChangeUserRoleCommand, void>;
}

export function createUsersRouter(deps: UsersEndpointsDeps): Hono<OrbitHttpEnv> {
  const router = new Hono<OrbitHttpEnv>();

  router.post("/api/users/register", async (c) => {
    if (deps.isOidcMode) {
      return problemResponse(c, LOCAL_AUTH_DISABLED_REGISTER);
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

  router.post("/api/users/login", async (c) => {
    if (deps.isOidcMode) {
      return problemResponse(c, LOCAL_AUTH_DISABLED_LOGIN);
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

  router.get("/api/users/me", requirePermission("users:read"), async (c) => {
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

  router.get("/api/users", requirePermission("users:modify"), async (c) => {
    const result = await deps.getUsersHandler.handle({});
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });

  router.put("/api/users/me/profile", requirePermission("users:read"), async (c) => {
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

  router.put("/api/users/:id/role", requirePermission("users:modify"), async (c) => {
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

  return router;
}
