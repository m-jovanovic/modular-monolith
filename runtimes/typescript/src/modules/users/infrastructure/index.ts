import type { Hono } from "hono";
import type {
  CacheService,
  Clock,
  CommandHandler,
  DbQueryExecutor,
  DomainEventHandler,
  IEventBus,
  IPermissionService,
  JwtProvider,
  PasswordHasher,
} from "../../../common/application/index.js";
import {
  ModuleOutboxProcessor,
  type ModuleSchemaRegistry,
  type OutboxActivityTracker,
  OutboxWakeupSignal,
  type PgPool,
} from "../../../common/infrastructure/index.js";
import type { OrbitHttpEnv } from "../../../common/presentation/index.js";
import {
  type RegisterUserCommand,
  createChangeUserRoleCommandHandler,
  createGetUserPermissionsQueryHandler,
  createGetUserQueryHandler,
  createGetUsersQueryHandler,
  createLoginUserCommandHandler,
  createProvisionExternalUserCommandHandler,
  createRegisterUserCommandHandler,
  createUpdateUserProfileCommandHandler,
  createUserProfileUpdatedDomainEventHandler,
  createUserRegisteredDomainEventHandler,
} from "../application/index.js";
import type {
  UserProfileUpdatedDomainEvent,
  UserRegisteredDomainEvent,
} from "../domain/index.js";
import { createUsersRouter } from "../presentation/index.js";
import { createPermissionService } from "./authorization/permission-service.js";
import { migrateUsersModule } from "./database/migrations.js";
import { USERS_SCHEMA } from "./database/schema.js";
import { createUsersOutboxSerializer } from "./outbox/outbox-serializer.js";
import { PgUserRepository, createUsersUnitOfWork } from "./users/user-repository.js";

export { USERS_SCHEMA, migrateUsersModule };

export interface UsersModuleRegistration {
  readonly router: Hono<OrbitHttpEnv>;
  readonly outboxProcessor: ModuleOutboxProcessor;
  readonly permissionService: IPermissionService;
  readonly registerUserHandler: CommandHandler<RegisterUserCommand, string>;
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
  const unitOfWork = createUsersUnitOfWork(deps.pool, USERS_SCHEMA, wakeupSignal);
  const readUserRepo = new PgUserRepository(deps.pool, USERS_SCHEMA, wakeupSignal, null);

  const getUserHandler = createGetUserQueryHandler(deps.dbQuery);
  const getUsersHandler = createGetUsersQueryHandler(deps.dbQuery);
  const getUserPermissionsHandler = createGetUserPermissionsQueryHandler(deps.dbQuery);

  const registerUserHandler = createRegisterUserCommandHandler({
    unitOfWork,
    passwordHasher: deps.passwordHasher,
    clock: deps.clock,
  });

  const provisionExternalUserHandler = createProvisionExternalUserCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });

  const loginUserHandler = createLoginUserCommandHandler({
    userRepository: readUserRepo,
    unitOfWork,
    passwordHasher: deps.passwordHasher,
    jwtProvider: deps.jwtProvider,
    getUserPermissionsHandler,
  });

  const updateProfileHandler = createUpdateUserProfileCommandHandler({
    unitOfWork,
    clock: deps.clock,
  });

  const changeRoleHandler = createChangeUserRoleCommandHandler({
    unitOfWork,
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
