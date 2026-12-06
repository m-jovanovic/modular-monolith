import { UsersDb } from "../database/users-db.js";
import { type InMemoryCacheService } from "../../../common/auth/cache.js";
import { isValidUuid } from "../../../common/kernel.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import { Role, UserErrors } from "../domain/index.js";
import type { Hono } from "hono";
import { type AppHttpEnv, parseJsonBody, requirePermission, resultProblemResponse } from "../../../common/web/api-results.js";
import { USERS_MODIFY_PERMISSION } from "./permissions.js";

export interface ChangeUserRoleCommand {
  readonly userId: string;
  readonly roleName: string;
}

export function validateChangeRole(cmd: ChangeUserRoleCommand): readonly DomainError[] {
  const errors: DomainError[] = [];
  if (!isValidUuid(cmd.userId)) {
    errors.push(Errors.validationItem("UserId.Invalid", "Valid userId is required."));
  }
  if (typeof cmd.roleName !== "string" || cmd.roleName.trim().length === 0 || cmd.roleName.length > 50) {
    errors.push(Errors.validationItem("RoleName.Invalid", "Role name is required (max 50 chars)."));
  }
  return errors;
}

export class ChangeUserRoleCommandHandler {
  public constructor(
    private readonly deps: {
  db: UsersDb;
  cacheService: InMemoryCacheService;
},
  ) {}

  public async handle(command: ChangeUserRoleCommand): Promise<Result<void>> {
    const failures = validateChangeRole(command);
    if (failures.length > 0) {
      return Result.fail<void>(Errors.validation(failures));
    }

    const role = Role.fromName(command.roleName.trim());
    if (!role) {
      return Result.fail(UserErrors.invalidRole(command.roleName));
    }

    let targetIdentityId: string | null = null;
    const txResult = await this.deps.db.runInTransaction(async (tx) => {
      const user = await tx.getUser(command.userId);
      if (!user) {
        return Result.fail(UserErrors.notFound(command.userId));
      }
      targetIdentityId = user.identityId;
      user.setSingleRole(role);
      await tx.updateUser(user);
      return Result.ok();
    });

    if (txResult.isSuccess && targetIdentityId) {
      this.deps.cacheService.remove(`auth:permissions:${targetIdentityId}`);
    }

    return txResult;
  }
}

export function registerChangeUserRoleEndpoint(
  router: Hono<AppHttpEnv>,
  deps: {
    readonly changeRoleHandler: ChangeUserRoleCommandHandler;
  },
): void {
  router.put("/api/users/:id/role", requirePermission(USERS_MODIFY_PERMISSION), async (c) => {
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
}
