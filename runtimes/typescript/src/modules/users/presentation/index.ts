import { Hono, type MiddlewareHandler } from "hono";
import type { CommandHandler, QueryHandler } from "../../../common/application/index.js";
import type { OrbitHttpEnv } from "../../../common/presentation/index.js";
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
import {
  registerLoginUserEndpoint,
  registerRegisterUserEndpoint,
} from "./authentication/index.js";
import {
  registerChangeUserRoleEndpoint,
  registerGetCurrentUserEndpoint,
  registerGetUsersEndpoint,
  registerUpdateUserProfileEndpoint,
} from "./users/index.js";

export * from "./permissions.js";

export interface UsersEndpointsDeps {
  readonly isOidcMode: boolean;
  readonly registerUserHandler: CommandHandler<RegisterUserCommand, string>;
  readonly loginUserHandler: CommandHandler<LoginUserCommand, AuthTokenResponse>;
  readonly getUserHandler: QueryHandler<GetUserQuery, UserResponse>;
  readonly getUsersHandler: QueryHandler<GetUsersQuery, readonly UserResponse[]>;
  readonly updateProfileHandler: CommandHandler<UpdateUserProfileCommand, void>;
  readonly changeRoleHandler: CommandHandler<ChangeUserRoleCommand, void>;
}

export function passwordRequestLimit(capacity = 4): MiddlewareHandler<OrbitHttpEnv> {
  let active = 0;
  return async (c, next) => {
    if (active >= capacity) {
      c.header("Retry-After", "1");
      return c.body(null, 429);
    }
    active++;
    try {
      return await next();
    } finally {
      active--;
    }
  };
}

export function createUsersRouter(deps: UsersEndpointsDeps): Hono<OrbitHttpEnv> {
  const router = new Hono<OrbitHttpEnv>();

  const limit = passwordRequestLimit();
  router.use("/api/users/register", limit);
  router.use("/api/users/login", limit);
  registerRegisterUserEndpoint(router, deps);
  registerLoginUserEndpoint(router, deps);
  registerGetCurrentUserEndpoint(router, deps);
  registerGetUsersEndpoint(router, deps);
  registerUpdateUserProfileEndpoint(router, deps);
  registerChangeUserRoleEndpoint(router, deps);

  return router;
}
