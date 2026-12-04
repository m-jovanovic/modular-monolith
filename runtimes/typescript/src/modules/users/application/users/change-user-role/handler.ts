import {
  type CacheService,
  type CommandHandler,
  withValidation,
} from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { Role, UserErrors, type UsersUnitOfWork } from "../../../domain/index.js";
import type { ChangeUserRoleCommand } from "./command.js";
import { validateChangeRole } from "./validator.js";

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
