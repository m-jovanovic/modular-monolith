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
  OutboxSerializerRegistry,
  OutboxWakeupSignal,
  type PgPool,
  type PgPoolClient,
  type SchemaTransactionContext,
  applyModuleSchemaMigration,
  getActiveSchemaTransaction,
  insertOutboxMessages,
  runInSchemaTransaction,
} from "../../../common/infrastructure/index.js";
import type { OrbitHttpEnv } from "../../../common/presentation/index.js";
import {
  type RegisterUserCommand,
  createChangeUserRoleCommandHandler,
  createGetUserPermissionsQueryHandler,
  createGetUserQueryHandler,
  createGetUsersQueryHandler,
  createLoginUserCommandHandler,
  createPermissionService,
  createProvisionExternalUserCommandHandler,
  createRegisterUserCommandHandler,
  createUpdateUserProfileCommandHandler,
  createUserProfileUpdatedDomainEventHandler,
  createUserRegisteredDomainEventHandler,
} from "../application/index.js";
import {
  ALL_PERMISSIONS,
  ROLE_PERMISSION_GRANTS,
  Role,
  type RoleName,
  User,
  type UserProfileUpdatedDomainEvent,
  type UserRegisteredDomainEvent,
  type UserRepository,
  type UsersUnitOfWork,
} from "../domain/index.js";
import { createUsersRouter } from "../presentation/index.js";

export const USERS_SCHEMA = "users";

const USERS_DOMAIN_DDL = `
CREATE TABLE IF NOT EXISTS users.permissions (
    code varchar(100) PRIMARY KEY
);

CREATE TABLE IF NOT EXISTS users.roles (
    name varchar(50) PRIMARY KEY
);

CREATE TABLE IF NOT EXISTS users.role_permissions (
    role_name varchar(50) NOT NULL REFERENCES users.roles(name) ON DELETE CASCADE,
    permission_code varchar(100) NOT NULL REFERENCES users.permissions(code) ON DELETE CASCADE,
    PRIMARY KEY (role_name, permission_code)
);
CREATE INDEX IF NOT EXISTS ix_role_permissions_permission_code ON users.role_permissions (permission_code);

CREATE TABLE IF NOT EXISTS users.users (
    id uuid PRIMARY KEY,
    email varchar(256) NOT NULL,
    first_name varchar(100) NOT NULL,
    last_name varchar(100) NOT NULL,
    password_hash varchar(512) NULL,
    identity_id varchar(128) NOT NULL,
    is_active boolean NOT NULL,
    created_at_utc timestamptz NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_users_email ON users.users (email);
CREATE UNIQUE INDEX IF NOT EXISTS ix_users_identity_id ON users.users (identity_id);

CREATE TABLE IF NOT EXISTS users.user_roles (
    user_id uuid NOT NULL REFERENCES users.users(id) ON DELETE CASCADE,
    role_name varchar(50) NOT NULL REFERENCES users.roles(name) ON DELETE CASCADE,
    PRIMARY KEY (user_id, role_name)
);
CREATE INDEX IF NOT EXISTS ix_user_roles_role_name ON users.user_roles (role_name);
`;

export async function migrateUsersModule(pool: PgPool): Promise<void> {
  await applyModuleSchemaMigration({
    pool,
    schemaName: USERS_SCHEMA,
    version: "20261202105234_InitialCreate",
    domainDdlSql: USERS_DOMAIN_DDL,
    seedSqlOrHook: async (client: PgPoolClient) => {
      for (const perm of ALL_PERMISSIONS) {
        await client.query(
          "INSERT INTO users.permissions (code) VALUES ($1) ON CONFLICT (code) DO NOTHING",
          [perm],
        );
      }

      const roleNames: RoleName[] = ["Admin", "CatalogManager", "WarehouseOperator", "Customer"];
      for (const roleName of roleNames) {
        await client.query(
          "INSERT INTO users.roles (name) VALUES ($1) ON CONFLICT (name) DO NOTHING",
          [roleName],
        );
        for (const permCode of ROLE_PERMISSION_GRANTS[roleName]) {
          await client.query(
            `INSERT INTO users.role_permissions (role_name, permission_code)
             VALUES ($1, $2)
             ON CONFLICT (role_name, permission_code) DO NOTHING`,
            [roleName, permCode],
          );
        }
      }
    },
  });
}

interface UserDbRow {
  id: string;
  email: string;
  first_name: string;
  last_name: string;
  password_hash: string | null;
  identity_id: string;
  is_active: boolean;
  created_at_utc: Date | string;
  role_name: string | null;
}

function hydrateUserFromRows(rows: readonly UserDbRow[]): User | null {
  const first = rows[0];
  if (!first) {
    return null;
  }
  const roles: Role[] = [];
  for (const r of rows) {
    if (r.role_name) {
      const parsed = Role.fromName(r.role_name);
      if (parsed && !roles.some((x) => x.name === parsed.name)) {
        roles.push(parsed);
      }
    }
  }
  return User.rehydrate({
    id: first.id,
    email: first.email,
    firstName: first.first_name,
    lastName: first.last_name,
    passwordHash: first.password_hash,
    identityId: first.identity_id,
    isActive: Boolean(first.is_active),
    createdAtUtc: new Date(first.created_at_utc),
    roles,
  });
}

class PgUserRepository implements UserRepository {
  private readonly pool: PgPool;
  private readonly tx: SchemaTransactionContext | null;
  private readonly wakeupSignal: OutboxWakeupSignal;

  public constructor(
    pool: PgPool,
    wakeupSignal: OutboxWakeupSignal,
    tx: SchemaTransactionContext | null = null,
  ) {
    this.pool = pool;
    this.wakeupSignal = wakeupSignal;
    this.tx = tx;
  }

  private get queryRunner(): PgPool | PgPoolClient {
    return this.tx?.client ?? getActiveSchemaTransaction(USERS_SCHEMA)?.client ?? this.pool;
  }

  public async getById(id: string): Promise<User | null> {
    const res = await this.queryRunner.query<UserDbRow>(
      `SELECT u.id, u.email, u.first_name, u.last_name, u.password_hash, u.identity_id, u.is_active, u.created_at_utc, ur.role_name
       FROM users.users u
       LEFT JOIN users.user_roles ur ON ur.user_id = u.id
       WHERE u.id = $1::uuid`,
      [id],
    );
    return hydrateUserFromRows(res.rows);
  }

  public async getByIdentityId(identityId: string): Promise<User | null> {
    const res = await this.queryRunner.query<UserDbRow>(
      `SELECT u.id, u.email, u.first_name, u.last_name, u.password_hash, u.identity_id, u.is_active, u.created_at_utc, ur.role_name
       FROM users.users u
       LEFT JOIN users.user_roles ur ON ur.user_id = u.id
       WHERE u.identity_id = $1`,
      [identityId],
    );
    return hydrateUserFromRows(res.rows);
  }

  public async getByEmail(email: string): Promise<User | null> {
    const res = await this.queryRunner.query<UserDbRow>(
      `SELECT u.id, u.email, u.first_name, u.last_name, u.password_hash, u.identity_id, u.is_active, u.created_at_utc, ur.role_name
       FROM users.users u
       LEFT JOIN users.user_roles ur ON ur.user_id = u.id
       WHERE u.email = $1`,
      [email],
    );
    return hydrateUserFromRows(res.rows);
  }

  public async existsByEmail(email: string): Promise<boolean> {
    const res = await this.queryRunner.query(
      "SELECT 1 FROM users.users WHERE email = $1 LIMIT 1",
      [email],
    );
    return Boolean(res.rowCount && res.rowCount > 0);
  }

  public async insert(user: User): Promise<void> {
    const activeTx = this.tx ?? getActiveSchemaTransaction(USERS_SCHEMA);
    if (!activeTx) {
      throw new Error("UserRepository.insert must run within UsersUnitOfWork transaction.");
    }

    await activeTx.client.query(
      `INSERT INTO users.users (id, email, first_name, last_name, password_hash, identity_id, is_active, created_at_utc)
       VALUES ($1, $2, $3, $4, $5, $6, $7, $8)`,
      [
        user.id,
        user.email,
        user.firstName,
        user.lastName,
        user.passwordHash,
        user.identityId,
        user.isActive,
        user.createdAtUtc,
      ],
    );

    for (const role of user.roles) {
      await activeTx.client.query(
        "INSERT INTO users.user_roles (user_id, role_name) VALUES ($1, $2)",
        [user.id, role.name],
      );
    }

    await insertOutboxMessages(activeTx, USERS_SCHEMA, [user], this.wakeupSignal);
  }

  public async update(user: User): Promise<void> {
    const activeTx = this.tx ?? getActiveSchemaTransaction(USERS_SCHEMA);
    if (!activeTx) {
      throw new Error("UserRepository.update must run within UsersUnitOfWork transaction.");
    }

    await activeTx.client.query(
      `UPDATE users.users
       SET email = $2,
           first_name = $3,
           last_name = $4,
           password_hash = $5,
           identity_id = $6,
           is_active = $7
       WHERE id = $1::uuid`,
      [
        user.id,
        user.email,
        user.firstName,
        user.lastName,
        user.passwordHash,
        user.identityId,
        user.isActive,
      ],
    );

    await activeTx.client.query("DELETE FROM users.user_roles WHERE user_id = $1::uuid", [user.id]);
    for (const role of user.roles) {
      await activeTx.client.query(
        "INSERT INTO users.user_roles (user_id, role_name) VALUES ($1, $2)",
        [user.id, role.name],
      );
    }

    await insertOutboxMessages(activeTx, USERS_SCHEMA, [user], this.wakeupSignal);
  }
}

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
  const unitOfWork: UsersUnitOfWork = {
    async runInTransaction<T>(work: (repo: UserRepository) => Promise<T>): Promise<T> {
      return runInSchemaTransaction(deps.pool, USERS_SCHEMA, async (tx) => {
        const repo = new PgUserRepository(deps.pool, wakeupSignal, tx);
        return work(repo);
      });
    },
  };

  const readUserRepo = new PgUserRepository(deps.pool, wakeupSignal, null);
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
