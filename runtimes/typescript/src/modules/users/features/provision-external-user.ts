import { UsersDb } from "../database/users-db.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import { type Clock } from "../../../common/application/index.js";
import { Role, User, UserErrors } from "../domain/index.js";

export interface ProvisionExternalUserCommand {
  readonly identityId: string;
  readonly email: string;
  readonly firstName: string;
  readonly lastName: string;
}

export function validateProvisionExternalUser(
  cmd: ProvisionExternalUserCommand,
): readonly DomainError[] {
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

export class ProvisionExternalUserCommandHandler {
  public constructor(
    private readonly deps: {
  db: UsersDb;
  clock: Clock;
},
  ) {}

  public async handle(command: ProvisionExternalUserCommand): Promise<Result<string>> {
    const failures = validateProvisionExternalUser(command);
    if (failures.length > 0) {
      return Result.fail<string>(Errors.validation(failures));
    }

    return this.deps.db.runInTransaction(async (repo) => {
      const byIdentity = await repo.getByIdentityId(command.identityId.trim());
      if (byIdentity) {
        return Result.ok(byIdentity.id);
      }

      const normalizedEmail = command.email.trim().toLowerCase();
      const byEmail = await repo.getByEmail(normalizedEmail);
      if (byEmail) {
        return Result.fail<string>(UserErrors.emailAlreadyInUse);
      }

      const created = User.createFromExternalIdentity({
        identityId: command.identityId,
        email: normalizedEmail,
        firstName: command.firstName,
        lastName: command.lastName,
        initialRole: Role.Customer,
        createdAtUtc: this.deps.clock.utcNow(),
      });
      if (created.isFailure) {
        return Result.fail<string>(created.error);
      }

      await repo.insert(created.value);
      return Result.ok(created.value.id);
    });
  }
}
