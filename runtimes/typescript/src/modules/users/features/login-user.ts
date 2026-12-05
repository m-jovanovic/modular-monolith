import { GetUserPermissionsQueryHandler } from "./get-user-permissions.js";
import { UserRepository } from "../database/user-repository.js";
import { UsersDb } from "../database/users-db.js";
import { isValidEmail, type JwtProvider, type PasswordHasher } from "../../../common/application/index.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import { UserErrors } from "../domain/index.js";

import type { Hono } from "hono";
import { type OrbitHttpEnv, parseJsonBody, problemResponse, resultProblemResponse } from "../../../common/presentation/index.js";

export interface LoginUserCommand {
  readonly email: string;
  readonly password: string;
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

export function validateLoginUser(cmd: LoginUserCommand): readonly DomainError[] {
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

export class LoginUserCommandHandler {
  public constructor(
    private readonly deps: {
  userRepository: UserRepository;
  db?: UsersDb;
  passwordHasher: PasswordHasher;
  jwtProvider: JwtProvider;
  getUserPermissionsHandler: GetUserPermissionsQueryHandler;
},
  ) {}

  public async handle(command: LoginUserCommand): Promise<Result<AuthTokenResponse>> {
    const failures = validateLoginUser(command);
    if (failures.length > 0) {
      return Result.fail<AuthTokenResponse>(Errors.validation(failures));
    }

    const normalizedEmail = command.email.trim().toLowerCase();
    const user = await this.deps.userRepository.getByEmail(normalizedEmail);

    if (!user || !user.passwordHash) {
      await this.deps.passwordHasher.verify(command.password, DUMMY_ARGON2ID_HASH);
      return Result.fail<AuthTokenResponse>(UserErrors.invalidCredentials);
    }

    if (!(await this.deps.passwordHasher.verify(command.password, user.passwordHash))) {
      return Result.fail<AuthTokenResponse>(UserErrors.invalidCredentials);
    }

    if (!user.isActive) {
      return Result.fail<AuthTokenResponse>(UserErrors.deactivated);
    }

    if (!user.passwordHash.startsWith("$argon2id$") && this.deps.db) {
      const upgraded = await this.deps.passwordHasher.hash(command.password);
      await this.deps.db.runInTransaction(async (repo) => {
        user.upgradePasswordHash(upgraded);
        await repo.update(user);
      });
    }

    const roles = user.roles.map((r) => r.name).sort();
    const accessToken = await this.deps.jwtProvider.createToken(
      user.id,
      user.identityId,
      user.email,
      roles,
    );

    const permRes = await this.deps.getUserPermissionsHandler.handle({ identityId: user.identityId });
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
  }
}

export function registerLoginUserEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly isOidcMode: boolean;
    readonly loginUserHandler: LoginUserCommandHandler;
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
