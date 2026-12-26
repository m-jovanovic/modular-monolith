import { UsersDb } from "../database/users-db.js";
import { type InMemoryCacheService, permissionCacheKey } from "../../../common/auth/cache.js";
import { Validator } from "../../../common/kernel.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import { UserErrors } from "../domain/index.js";
import type { Hono } from "hono";
import { type AppHttpEnv, noContent, parseJsonBody, requirePermission, resultProblemResponse, uuidParam } from "../../../common/web/api-results.js";
import { USERS_MODIFY_PERMISSION } from "./permissions.js";

export interface ChangeUserStatusCommand {
  readonly userId: string;
  readonly isActive: boolean | undefined;
}

export function validateChangeStatus(cmd: ChangeUserStatusCommand): readonly DomainError[] {
  const v = new Validator();
  v.notEmptyUuid("UserId", cmd.userId);
  v.rule("IsActive", "NotEmpty", cmd.isActive !== undefined, "'IsActive' must not be empty.");
  return v.errors;
}

/** Deactivates a user, who can then neither sign in nor use a token they already have, or activates them again. */
export class ChangeUserStatusCommandHandler {
  public constructor(
    private readonly deps: {
      db: UsersDb;
      cacheService: InMemoryCacheService;
    },
  ) {}

  public async handle(command: ChangeUserStatusCommand): Promise<Result<void>> {
    const failures = validateChangeStatus(command);
    if (failures.length > 0) {
      return Result.fail<void>(Errors.validation(failures));
    }

    let targetIdentityId: string | null = null;
    const txResult = await this.deps.db.runInTransaction(async (tx) => {
      const otherAdministrators = await tx.lockOtherAdministrators(command.userId);
      const user = await tx.getUser(command.userId);
      if (!user) {
        return Result.fail(UserErrors.notFound(command.userId));
      }
      if (!command.isActive && user.isActiveAdministrator && !otherAdministrators) {
        return Result.fail(UserErrors.lastAdministrator);
      }
      targetIdentityId = user.identityId;
      if (command.isActive) {
        user.activate();
      } else {
        user.deactivate();
      }
      await tx.updateStatus(user);
      return Result.ok();
    });

    if (txResult.isSuccess && targetIdentityId) {
      this.deps.cacheService.remove(permissionCacheKey(targetIdentityId));
    }

    return txResult;
  }
}

export function registerChangeUserStatusEndpoint(
  router: Hono<AppHttpEnv>,
  deps: {
    readonly changeStatusHandler: ChangeUserStatusCommandHandler;
  },
): void {
  router.put("/api/users/:id/status", requirePermission(USERS_MODIFY_PERMISSION), uuidParam("id"), async (c) => {
    const id = c.req.param("id");
    const bodyResult = await parseJsonBody<{ isActive?: boolean }>(c, { isActive: "boolean" });
    if (bodyResult.isFailure) {
      return resultProblemResponse(c, bodyResult);
    }

    const result = await deps.changeStatusHandler.handle({
      userId: id,
      isActive: bodyResult.value.isActive,
    });

    return noContent(c, result);
  });
}
