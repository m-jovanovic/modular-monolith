import type { DbQueryExecutor } from "../../../common/database.js";
import { isValidEmail, Validator } from "../../../common/kernel.js";
import { type HmacJwtProvider } from "../../../common/auth/jwt.js";
import { type Argon2idPasswordHasher } from "../../../common/auth/crypto.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import { Role, UserErrors } from "../domain/index.js";

import type { Hono } from "hono";
import { type AppHttpEnv, parseJsonBody, problemResponse, resultProblemResponse } from "../../../common/web/api-results.js";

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
  const v = new Validator();
  v.notEmpty("Email", cmd.email).format("Email", isValidEmail(cmd.email));
  v.notEmpty("Password", cmd.password);
  return v.errors;
}

const DUMMY_ARGON2ID_HASH =
  "$argon2id$v=19$m=19456,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$hFDIdEJ2XZhoZoy4PXLzYUEuMaEMBvk96XyNVwczjpY";

export class LoginUserCommandHandler {
  public constructor(
    private readonly deps: {
      db: DbQueryExecutor;
      passwordHasher: Argon2idPasswordHasher;
      jwtProvider: HmacJwtProvider;
    },
  ) {}

  public async handle(command: LoginUserCommand, signal?: AbortSignal): Promise<Result<AuthTokenResponse>> {
    const failures = validateLoginUser(command);
    if (failures.length > 0) {
      return Result.fail<AuthTokenResponse>(Errors.validation(failures));
    }

    const normalizedEmail = command.email.trim().toLowerCase();
    const [user] = await this.deps.db.query<{ id: string; identity_id: string; password_hash: string | null }>(
      "SELECT id, identity_id, password_hash FROM users.users WHERE email = $1",
      [normalizedEmail],
    );

    if (!user?.password_hash) {
      await this.deps.passwordHasher.verify(command.password, DUMMY_ARGON2ID_HASH, signal);
      return Result.fail<AuthTokenResponse>(UserErrors.invalidCredentials);
    }

    if (!(await this.deps.passwordHasher.verify(command.password, user.password_hash, signal))) {
      return Result.fail<AuthTokenResponse>(UserErrors.invalidCredentials);
    }

    // A role change or deactivation can commit during hashing. Read the active account and grants together.
    const rows = await this.deps.db.query<{
      email: string; first_name: string; last_name: string; role_name: string | null; permission_code: string | null;
    }>(
      `SELECT u.email, u.first_name, u.last_name, ur.role_name, rp.permission_code
       FROM users.users u
       LEFT JOIN users.user_roles ur ON ur.user_id = u.id
       LEFT JOIN users.role_permissions rp ON rp.role_name = ur.role_name
       WHERE u.id = $1 AND u.identity_id = $2 AND u.is_active`,
      [user.id, user.identity_id],
    );
    const current = rows[0];
    if (!current) {
      return Result.fail<AuthTokenResponse>(UserErrors.deactivated);
    }

    const roles = new Set<string>();
    const permissions = new Set<string>();
    for (const row of rows) {
      if (row.role_name && Role.fromName(row.role_name)) roles.add(row.role_name);
      if (row.permission_code !== null) permissions.add(row.permission_code);
    }
    const roleNames = [...roles].sort();
    const accessToken = await this.deps.jwtProvider.createToken(user.id, user.identity_id, current.email, roleNames);

    return Result.ok({
      accessToken,
      userId: user.id,
      email: current.email,
      firstName: current.first_name,
      lastName: current.last_name,
      roles: roleNames,
      permissions: [...permissions].sort(),
    });
  }
}

export function registerLoginUserEndpoint(
  router: Hono<AppHttpEnv>,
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
    }>(c, { email: "string", password: "password" });
    if (bodyResult.isFailure) {
      return resultProblemResponse(c, bodyResult);
    }

    const result = await deps.loginUserHandler.handle({
      email: bodyResult.value.email ?? "",
      password: bodyResult.value.password ?? "",
    }, c.req.raw.signal);

    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }

    return c.json(result.value, 200);
  });
}
