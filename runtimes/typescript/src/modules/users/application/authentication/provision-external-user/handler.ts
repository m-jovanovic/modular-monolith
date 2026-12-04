import {
  type Clock,
  type CommandHandler,
  withValidation,
} from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { Role, User, type UsersUnitOfWork } from "../../../domain/index.js";
import type { ProvisionExternalUserCommand } from "./command.js";
import { validateProvisionExternalUser } from "./validator.js";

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
