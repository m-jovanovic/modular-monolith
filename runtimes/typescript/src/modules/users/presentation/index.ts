import { Hono } from "hono";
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

export function createUsersRouter(deps: UsersEndpointsDeps): Hono<OrbitHttpEnv> {
  const router = new Hono<OrbitHttpEnv>();

  registerRegisterUserEndpoint(router, deps);
  registerLoginUserEndpoint(router, deps);
  registerGetCurrentUserEndpoint(router, deps);
  registerGetUsersEndpoint(router, deps);
  registerUpdateUserProfileEndpoint(router, deps);
  registerChangeUserRoleEndpoint(router, deps);

  return router;
}
