import {
  type Clock,
  type CommandHandler,
  withValidation,
} from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { UserErrors, type UsersUnitOfWork } from "../../../domain/index.js";
import type { UpdateUserProfileCommand } from "./command.js";
import { validateUpdateProfile } from "./validator.js";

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
