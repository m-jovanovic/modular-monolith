import { UsersDb } from "./database/users-db.js";
import { Hono, type MiddlewareHandler } from "hono";
import type { CacheService, Clock, DbQueryExecutor, DomainEventHandler, IEventBus, IPermissionService, JwtProvider, PasswordHasher } from "../../common/application/index.js";
import { ModuleOutboxProcessor, type ModuleSchemaRegistry, type OutboxActivityTracker, OutboxSerializerRegistry, OutboxWakeupSignal, type PgPool } from "../../common/infrastructure/index.js";
import type { OrbitHttpEnv } from "../../common/presentation/index.js";
import { RegisterUserCommandHandler, createUserRegisteredDomainEventHandler, registerRegisterUserEndpoint } from "./features/register-user.js";
import { ChangeUserRoleCommandHandler, registerChangeUserRoleEndpoint } from "./features/change-user-role.js";
import { GetUserPermissionsQueryHandler } from "./features/get-user-permissions.js";
import { GetUserQueryHandler, registerGetCurrentUserEndpoint } from "./features/get-user.js";
import { GetUsersQueryHandler, registerGetUsersEndpoint } from "./features/get-users.js";
import { LoginUserCommandHandler, registerLoginUserEndpoint } from "./features/login-user.js";
import { ProvisionExternalUserCommandHandler } from "./features/provision-external-user.js";
import { UpdateUserProfileCommandHandler, createUserProfileUpdatedDomainEventHandler, registerUpdateUserProfileEndpoint } from "./features/update-user-profile.js";
import type { UserProfileUpdatedDomainEvent, UserRegisteredDomainEvent } from "./domain/index.js";
import { createPermissionService } from "./features/permission-service.js";
import { migrateUsersModule } from "./database/migrations.js";
import { USERS_SCHEMA } from "./database/schema.js";
import { UserRepository } from "./database/user-repository.js";

export { USERS_SCHEMA, migrateUsersModule };

export interface UsersModuleRegistration {
  readonly router: Hono<OrbitHttpEnv>;
  readonly outboxProcessor: ModuleOutboxProcessor;
  readonly permissionService: IPermissionService;
  readonly registerUserHandler: RegisterUserCommandHandler;
}

export function registerUsersModule(deps: {
  pool: PgPool;
  dbQuery: DbQueryExecutor;
  eventBus: IEventBus;
  cacheService: CacheService;
  clock: Clock;
  passwordHasher: PasswordHasher;
  jwtProvider: JwtProvider;
  isOidcMode: boolean;
  schemaRegistry: ModuleSchemaRegistry;
  outboxActivityTracker: OutboxActivityTracker;
}): UsersModuleRegistration {
  deps.schemaRegistry.register({
    moduleName: "Users",
    schemaName: USERS_SCHEMA,
    dbContext: "UsersDbContext",
  });

  const wakeupSignal = new OutboxWakeupSignal();
  const db = new UsersDb(deps.pool, wakeupSignal);
  const readUserRepo = new UserRepository(deps.pool, USERS_SCHEMA, wakeupSignal, null);

  const getUserHandler = new GetUserQueryHandler(deps.dbQuery);
  const getUsersHandler = new GetUsersQueryHandler(deps.dbQuery);
  const getUserPermissionsHandler = new GetUserPermissionsQueryHandler(deps.dbQuery);

  const registerUserHandler = new RegisterUserCommandHandler({
    db,
    passwordHasher: deps.passwordHasher,
    clock: deps.clock,
  });

  const provisionExternalUserHandler = new ProvisionExternalUserCommandHandler({
    db,
    clock: deps.clock,
  });

  const loginUserHandler = new LoginUserCommandHandler({
    userRepository: readUserRepo,
    db,
    passwordHasher: deps.passwordHasher,
    jwtProvider: deps.jwtProvider,
    getUserPermissionsHandler,
  });

  const updateProfileHandler = new UpdateUserProfileCommandHandler({
    db,
    clock: deps.clock,
  });

  const changeRoleHandler = new ChangeUserRoleCommandHandler({
    db,
    cacheService: deps.cacheService,
  });

  const permissionService = createPermissionService({
    getUserPermissionsHandler,
    provisionExternalUserHandler,
  });

  const serializer = createUsersOutboxSerializer();

  const domainHandlers: readonly DomainEventHandler[] = [
    createUserRegisteredDomainEventHandler({
      getUserHandler,
      eventBus: deps.eventBus,
    }) as DomainEventHandler<UserRegisteredDomainEvent> as DomainEventHandler,
    createUserProfileUpdatedDomainEventHandler({
      eventBus: deps.eventBus,
    }) as DomainEventHandler<UserProfileUpdatedDomainEvent> as DomainEventHandler,
  ];

  const outboxProcessor = new ModuleOutboxProcessor({
    pool: deps.pool,
    schemaName: USERS_SCHEMA,
    contextName: "UsersDbContext",
    signal: wakeupSignal,
    serializer,
    activityTracker: deps.outboxActivityTracker,
    handlers: domainHandlers,
  });

  const router = createUsersRouter({
    isOidcMode: deps.isOidcMode,
    registerUserHandler,
    loginUserHandler,
    getUserHandler,
    getUsersHandler,
    updateProfileHandler,
    changeRoleHandler,
  });

  return {
    router,
    outboxProcessor,
    permissionService,
    registerUserHandler,
  };
}

export function createUsersOutboxSerializer(): OutboxSerializerRegistry {
  const serializer = new OutboxSerializerRegistry();
  serializer.register("Users.UserRegisteredDomainEvent", (raw) => ({
    id: String(raw["id"]),
    eventType: "Users.UserRegisteredDomainEvent",
    occurredOnUtc: new Date(String(raw["occurredOnUtc"])),
    userId: String(raw["userId"]),
  }));
  serializer.register("Users.UserProfileUpdatedDomainEvent", (raw) => ({
    id: String(raw["id"]),
    eventType: "Users.UserProfileUpdatedDomainEvent",
    occurredOnUtc: new Date(String(raw["occurredOnUtc"])),
    userId: String(raw["userId"]),
    firstName: String(raw["firstName"]),
    lastName: String(raw["lastName"]),
  }));
  return serializer;
}

export interface UsersEndpointsDeps {
  readonly isOidcMode: boolean;
  readonly registerUserHandler: RegisterUserCommandHandler;
  readonly loginUserHandler: LoginUserCommandHandler;
  readonly getUserHandler: GetUserQueryHandler;
  readonly getUsersHandler: GetUsersQueryHandler;
  readonly updateProfileHandler: UpdateUserProfileCommandHandler;
  readonly changeRoleHandler: ChangeUserRoleCommandHandler;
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
