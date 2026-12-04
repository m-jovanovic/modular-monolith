import {
  type CacheService,
  type Clock,
  type CommandHandler,
  type DbQueryExecutor,
  type DomainEventHandler,
  type ExternalIdentityInfo,
  type IEventBus,
  type IPermissionService,
  type JwtProvider,
  OrbitApplicationError,
  type PasswordHasher,
  type PermissionsResponse,
  type QueryHandler,
  isValidEmail,
  isValidUuid,
  withValidation,
} from "../../../common/application/index.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import {
  Role,
  User,
  UserErrors,
  type UserProfileUpdatedDomainEvent,
  type UserRegisteredDomainEvent,
  type UserRepository,
  type UsersUnitOfWork,
} from "../domain/index.js";
import {
  createUserProfileUpdatedIntegrationEvent,
  createUserRegisteredIntegrationEvent,
} from "../integration-events/index.js";

export interface UserResponse {
  readonly id: string;
  readonly email: string;
  readonly firstName: string;
  readonly lastName: string;
  readonly isActive: boolean;
  readonly createdAtUtc: string;
  readonly roles: readonly string[];
}

export interface AuthTokenResponse {
  readonly accessToken: string;
  readonly userId: string;
  readonly email: string;
  readonly firstName: string;
  readonly lastName: string;
  readonly roles: readonly string[];
  readonly permissions: readonly string[];
}

export interface RegisterUserCommand {
  readonly email: string;
  readonly password: string;
  readonly firstName: string;
  readonly lastName: string;
  readonly roleName?: string | null;
}

function validateRegisterUser(cmd: RegisterUserCommand): readonly DomainError[] {
  const errors: DomainError[] = [];
  if (!isValidEmail(cmd.email) || cmd.email.trim().length > 256) {
    errors.push(Errors.validationItem("Email.Invalid", "A valid email address (max 256 chars) is required."));
  }
  if (typeof cmd.password !== "string" || cmd.password.length < 8 || cmd.password.length > 128) {
    errors.push(
      Errors.validationItem("Password.Invalid", "Password must be between 8 and 128 characters."),
    );
  }
  if (typeof cmd.firstName !== "string" || cmd.firstName.trim().length === 0 || cmd.firstName.length > 100) {
    errors.push(
      Errors.validationItem("FirstName.Invalid", "First name is required and must be <= 100 characters."),
    );
  }
  if (typeof cmd.lastName !== "string" || cmd.lastName.trim().length === 0 || cmd.lastName.length > 100) {
    errors.push(
      Errors.validationItem("LastName.Invalid", "Last name is required and must be <= 100 characters."),
    );
  }
  return errors;
}

export function createRegisterUserCommandHandler(deps: {
  unitOfWork: UsersUnitOfWork;
  passwordHasher: PasswordHasher;
  clock: Clock;
}): CommandHandler<RegisterUserCommand, string> {
  return withValidation(validateRegisterUser, {
    async handle(command: RegisterUserCommand): Promise<Result<string>> {
      const normalizedEmail = command.email.trim().toLowerCase();
      const targetRole =
        command.roleName && command.roleName.trim().length > 0
          ? Role.fromName(command.roleName.trim())
          : Role.Customer;

      if (!targetRole) {
        return Result.fail<string>(UserErrors.invalidRole(command.roleName ?? ""));
      }

      const passwordHash = deps.passwordHasher.hash(command.password);
      return deps.unitOfWork.runInTransaction(async (repo) => {
        if (await repo.existsByEmail(normalizedEmail)) {
          return Result.fail<string>(UserErrors.emailAlreadyInUse);
        }

        const createResult = User.create({
          email: normalizedEmail,
          firstName: command.firstName,
          lastName: command.lastName,
          passwordHash,
          initialRole: targetRole,
          createdAtUtc: deps.clock.utcNow(),
        });

        if (createResult.isFailure) {
          return Result.fail<string>(createResult.error);
        }

        await repo.insert(createResult.value);
        return Result.ok(createResult.value.id);
      });
    },
  });
}

export interface ProvisionExternalUserCommand {
  readonly identityId: string;
  readonly email: string;
  readonly firstName: string;
  readonly lastName: string;
}

function validateProvisionExternalUser(cmd: ProvisionExternalUserCommand): readonly DomainError[] {
  const errors: DomainError[] = [];
  if (!cmd.identityId || cmd.identityId.trim().length === 0 || cmd.identityId.length > 128) {
    errors.push(Errors.validationItem("IdentityId.Invalid", "IdentityId is required (max 128 chars)."));
  }
  if (!cmd.email || cmd.email.trim().length === 0 || cmd.email.length > 256) {
    errors.push(Errors.validationItem("Email.Invalid", "Email is required (max 256 chars)."));
  }
  if (!cmd.firstName || cmd.firstName.trim().length === 0 || cmd.firstName.length > 100) {
    errors.push(Errors.validationItem("FirstName.Invalid", "First name is required (max 100 chars)."));
  }
  if (!cmd.lastName || cmd.lastName.trim().length === 0 || cmd.lastName.length > 100) {
    errors.push(Errors.validationItem("LastName.Invalid", "Last name is required (max 100 chars)."));
  }
  return errors;
}

export function createProvisionExternalUserCommandHandler(deps: {
  unitOfWork: UsersUnitOfWork;
  clock: Clock;
}): CommandHandler<ProvisionExternalUserCommand, string> {
  return withValidation(validateProvisionExternalUser, {
    async handle(command: ProvisionExternalUserCommand): Promise<Result<string>> {
      return deps.unitOfWork.runInTransaction(async (repo) => {
        const byIdentity = await repo.getByIdentityId(command.identityId.trim());
        if (byIdentity) {
          return Result.ok(byIdentity.id);
        }

        const normalizedEmail = command.email.trim().toLowerCase();
        const byEmail = await repo.getByEmail(normalizedEmail);
        if (byEmail) {
          byEmail.linkExternalIdentity(command.identityId);
          await repo.update(byEmail);
          return Result.ok(byEmail.id);
        }

        const created = User.createFromExternalIdentity({
          identityId: command.identityId,
          email: normalizedEmail,
          firstName: command.firstName,
          lastName: command.lastName,
          initialRole: Role.Customer,
          createdAtUtc: deps.clock.utcNow(),
        });
        if (created.isFailure) {
          return Result.fail<string>(created.error);
        }

        await repo.insert(created.value);
        return Result.ok(created.value.id);
      });
    },
  });
}

export interface LoginUserCommand {
  readonly email: string;
  readonly password: string;
}

function validateLoginUser(cmd: LoginUserCommand): readonly DomainError[] {
  const errors: DomainError[] = [];
  if (!isValidEmail(cmd.email)) {
    errors.push(Errors.validationItem("Email.Invalid", "A valid email address is required."));
  }
  if (typeof cmd.password !== "string" || cmd.password.length === 0) {
    errors.push(Errors.validationItem("Password.Required", "Password is required."));
  }
  return errors;
}

const DUMMY_ARGON2ID_HASH =
  "$argon2id$v=19$m=19456,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$ZQGE5cINHkJEr8WLJJ+pZuuJIGyZXKzd6vwppSnqIYE";

export function createLoginUserCommandHandler(deps: {
  userRepository: UserRepository;
  unitOfWork?: UsersUnitOfWork;
  passwordHasher: PasswordHasher;
  jwtProvider: JwtProvider;
  getUserPermissionsHandler: QueryHandler<GetUserPermissionsQuery, PermissionsResponse>;
}): CommandHandler<LoginUserCommand, AuthTokenResponse> {
  return withValidation(validateLoginUser, {
    async handle(command: LoginUserCommand): Promise<Result<AuthTokenResponse>> {
      const normalizedEmail = command.email.trim().toLowerCase();
      const user = await deps.userRepository.getByEmail(normalizedEmail);

      if (!user || !user.passwordHash) {
        deps.passwordHasher.verify(command.password, DUMMY_ARGON2ID_HASH);
        return Result.fail<AuthTokenResponse>(UserErrors.invalidCredentials);
      }

      if (!deps.passwordHasher.verify(command.password, user.passwordHash)) {
        return Result.fail<AuthTokenResponse>(UserErrors.invalidCredentials);
      }

      if (!user.isActive) {
        return Result.fail<AuthTokenResponse>(UserErrors.deactivated);
      }

      if (!user.passwordHash.startsWith("$argon2id$") && deps.unitOfWork) {
        const upgraded = deps.passwordHasher.hash(command.password);
        await deps.unitOfWork.runInTransaction(async (repo) => {
          user.upgradePasswordHash(upgraded);
          await repo.update(user);
        });
      }

      const roles = user.roles.map((r) => r.name).sort();
      const accessToken = await deps.jwtProvider.createToken(
        user.id,
        user.identityId,
        user.email,
        roles,
      );

      const permRes = await deps.getUserPermissionsHandler.handle({ identityId: user.identityId });
      const permissions = permRes.isSuccess ? Array.from(permRes.value.permissions).sort() : [];

      return Result.ok({
        accessToken,
        userId: user.id,
        email: user.email,
        firstName: user.firstName,
        lastName: user.lastName,
        roles,
        permissions,
      });
    },
  });
}

export interface UpdateUserProfileCommand {
  readonly userId: string;
  readonly firstName: string;
  readonly lastName: string;
}

function validateUpdateProfile(cmd: UpdateUserProfileCommand): readonly DomainError[] {
  const errors: DomainError[] = [];
  if (!isValidUuid(cmd.userId)) {
    errors.push(Errors.validationItem("UserId.Invalid", "Valid userId is required."));
  }
  if (typeof cmd.firstName !== "string" || cmd.firstName.trim().length === 0 || cmd.firstName.length > 100) {
    errors.push(
      Errors.validationItem("FirstName.Invalid", "First name is required and must be <= 100 characters."),
    );
  }
  if (typeof cmd.lastName !== "string" || cmd.lastName.trim().length === 0 || cmd.lastName.length > 100) {
    errors.push(
      Errors.validationItem("LastName.Invalid", "Last name is required and must be <= 100 characters."),
    );
  }
  return errors;
}

export function createUpdateUserProfileCommandHandler(deps: {
  unitOfWork: UsersUnitOfWork;
  clock: Clock;
}): CommandHandler<UpdateUserProfileCommand, void> {
  return withValidation(validateUpdateProfile, {
    async handle(command: UpdateUserProfileCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async (repo) => {
        const user = await repo.getById(command.userId);
        if (!user) {
          return Result.fail(UserErrors.notFound(command.userId));
        }

        const res = user.updateProfile(command.firstName, command.lastName, deps.clock.utcNow());
        if (res.isFailure) {
          return res;
        }

        await repo.update(user);
        return Result.ok();
      });
    },
  });
}

export interface ChangeUserRoleCommand {
  readonly userId: string;
  readonly roleName: string;
}

function validateChangeRole(cmd: ChangeUserRoleCommand): readonly DomainError[] {
  const errors: DomainError[] = [];
  if (!isValidUuid(cmd.userId)) {
    errors.push(Errors.validationItem("UserId.Invalid", "Valid userId is required."));
  }
  if (typeof cmd.roleName !== "string" || cmd.roleName.trim().length === 0 || cmd.roleName.length > 50) {
    errors.push(Errors.validationItem("RoleName.Invalid", "Role name is required (max 50 chars)."));
  }
  return errors;
}

export function createChangeUserRoleCommandHandler(deps: {
  unitOfWork: UsersUnitOfWork;
  cacheService: CacheService;
}): CommandHandler<ChangeUserRoleCommand, void> {
  return withValidation(validateChangeRole, {
    async handle(command: ChangeUserRoleCommand): Promise<Result<void>> {
      const role = Role.fromName(command.roleName.trim());
      if (!role) {
        return Result.fail(UserErrors.invalidRole(command.roleName));
      }

      let targetIdentityId: string | null = null;
      const txResult = await deps.unitOfWork.runInTransaction(async (repo) => {
        const user = await repo.getById(command.userId);
        if (!user) {
          return Result.fail(UserErrors.notFound(command.userId));
        }
        targetIdentityId = user.identityId;
        user.setSingleRole(role);
        await repo.update(user);
        return Result.ok();
      });

      if (txResult.isSuccess && targetIdentityId) {
        deps.cacheService.remove(`auth:permissions:${targetIdentityId}`);
      }

      return txResult;
    },
  });
}

interface UserFlatSqlRow extends Record<string, unknown> {
  id: string;
  email: string;
  first_name: string;
  last_name: string;
  is_active: boolean;
  created_at_utc: Date | string;
  role_name: string | null;
}

export interface GetUserQuery {
  readonly userId: string;
}

export function createGetUserQueryHandler(db: DbQueryExecutor): QueryHandler<GetUserQuery, UserResponse> {
  return {
    async handle(query: GetUserQuery): Promise<Result<UserResponse>> {
      const sql = `
        SELECT
          u.id,
          u.email,
          u.first_name,
          u.last_name,
          u.is_active,
          u.created_at_utc,
          ur.role_name
        FROM users.users u
        LEFT JOIN users.user_roles ur ON ur.user_id = u.id
        WHERE u.id = $1::uuid
      `;
      const rows = await db.query<UserFlatSqlRow>(sql, [query.userId]);
      const first = rows[0];
      if (!first) {
        return Result.fail<UserResponse>(UserErrors.notFound(query.userId));
      }

      const roles = Array.from(
        new Set(rows.map((r) => r.role_name).filter((r): r is string => Boolean(r && r.trim()))),
      ).sort();

      return Result.ok({
        id: first.id,
        email: first.email,
        firstName: first.first_name,
        lastName: first.last_name,
        isActive: Boolean(first.is_active),
        createdAtUtc: new Date(first.created_at_utc).toISOString(),
        roles,
      });
    },
  };
}

export type GetUsersQuery = Record<string, never>;

export function createGetUsersQueryHandler(
  db: DbQueryExecutor,
): QueryHandler<GetUsersQuery, readonly UserResponse[]> {
  return {
    async handle(_query: GetUsersQuery): Promise<Result<readonly UserResponse[]>> {
      const sql = `
        SELECT
          u.id,
          u.email,
          u.first_name,
          u.last_name,
          u.is_active,
          u.created_at_utc,
          ur.role_name
        FROM users.users u
        LEFT JOIN users.user_roles ur ON ur.user_id = u.id
        ORDER BY u.created_at_utc DESC
      `;
      const rows = await db.query<UserFlatSqlRow>(sql);
      const grouped = new Map<string, { head: UserFlatSqlRow; roles: Set<string> }>();

      for (const row of rows) {
        let entry = grouped.get(row.id);
        if (!entry) {
          entry = { head: row, roles: new Set<string>() };
          grouped.set(row.id, entry);
        }
        if (row.role_name && row.role_name.trim().length > 0) {
          entry.roles.add(row.role_name);
        }
      }

      const users: UserResponse[] = Array.from(grouped.values()).map(({ head, roles }) => ({
        id: head.id,
        email: head.email,
        firstName: head.first_name,
        lastName: head.last_name,
        isActive: Boolean(head.is_active),
        createdAtUtc: new Date(head.created_at_utc).toISOString(),
        roles: Array.from(roles).sort(),
      }));

      return Result.ok(users);
    },
  };
}

export interface GetUserPermissionsQuery {
  readonly identityId: string;
}

interface PermissionRow extends Record<string, unknown> {
  user_id: string;
  permission: string;
}

export function createGetUserPermissionsQueryHandler(
  db: DbQueryExecutor,
): QueryHandler<GetUserPermissionsQuery, PermissionsResponse> {
  return {
    async handle(query: GetUserPermissionsQuery): Promise<Result<PermissionsResponse>> {
      const sql = `
        SELECT DISTINCT
          u.id AS user_id,
          rp.permission_code AS permission
        FROM users.users u
        JOIN users.user_roles ur ON ur.user_id = u.id
        JOIN users.role_permissions rp ON rp.role_name = ur.role_name
        WHERE u.identity_id = $1 AND u.is_active = TRUE
      `;
      const rows = await db.query<PermissionRow>(sql, [query.identityId]);
      const first = rows[0];
      if (!first) {
        return Result.fail<PermissionsResponse>(
          Errors.notFound(
            "Users.PermissionsNotFound",
            `No active permissions found for identity '${query.identityId}'.`,
          ),
        );
      }

      return Result.ok({
        userId: first.user_id,
        permissions: new Set(rows.map((r) => r.permission)),
      });
    },
  };
}

export function createUserRegisteredDomainEventHandler(deps: {
  getUserHandler: QueryHandler<GetUserQuery, UserResponse>;
  eventBus: IEventBus;
}): DomainEventHandler<UserRegisteredDomainEvent> {
  return {
    handlerName: "Users.UserRegisteredDomainEventHandler",
    eventType: "Users.UserRegisteredDomainEvent",
    async handle(domainEvent: UserRegisteredDomainEvent): Promise<void> {
      const res = await deps.getUserHandler.handle({ userId: domainEvent.userId });
      if (res.isFailure) {
        throw new OrbitApplicationError("GetUserQuery", res.error);
      }

      await deps.eventBus.publish(
        createUserRegisteredIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          userId: res.value.id,
          email: res.value.email,
          firstName: res.value.firstName,
          lastName: res.value.lastName,
        }),
      );
    },
  };
}

export function createUserProfileUpdatedDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<UserProfileUpdatedDomainEvent> {
  return {
    handlerName: "Users.UserProfileUpdatedDomainEventHandler",
    eventType: "Users.UserProfileUpdatedDomainEvent",
    async handle(domainEvent: UserProfileUpdatedDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createUserProfileUpdatedIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          userId: domainEvent.userId,
          firstName: domainEvent.firstName,
          lastName: domainEvent.lastName,
        }),
      );
    },
  };
}

export function createPermissionService(deps: {
  getUserPermissionsHandler: QueryHandler<GetUserPermissionsQuery, PermissionsResponse>;
  provisionExternalUserHandler: CommandHandler<ProvisionExternalUserCommand, string>;
}): IPermissionService {
  return {
    async getUserPermissions(identityId: string): Promise<Result<PermissionsResponse>> {
      return deps.getUserPermissionsHandler.handle({ identityId });
    },
    async getOrProvisionExternalUser(
      externalIdentity: ExternalIdentityInfo,
    ): Promise<Result<PermissionsResponse>> {
      const provisioned = await deps.provisionExternalUserHandler.handle({
        identityId: externalIdentity.identityId,
        email: externalIdentity.email,
        firstName: externalIdentity.firstName,
        lastName: externalIdentity.lastName,
      });
      if (provisioned.isFailure) {
        return Result.fail<PermissionsResponse>(provisioned.error);
      }
      return deps.getUserPermissionsHandler.handle({ identityId: externalIdentity.identityId });
    },
  };
}
