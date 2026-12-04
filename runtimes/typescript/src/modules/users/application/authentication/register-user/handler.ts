import {
  type Clock,
  type CommandHandler,
  type PasswordHasher,
  withValidation,
} from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { Role, User, UserErrors, type UsersUnitOfWork } from "../../../domain/index.js";
import type { RegisterUserCommand } from "./command.js";
import { validateRegisterUser } from "./validator.js";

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

      const passwordHash = await deps.passwordHasher.hash(command.password);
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
