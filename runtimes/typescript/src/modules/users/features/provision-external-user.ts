import { isEmailConflict, isIdentityConflict, UsersDb } from "../database/users-db.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import { type Clock, Validator } from "../../../common/kernel.js";
import { Role, User, UserErrors } from "../domain/index.js";

export interface ProvisionExternalUserCommand {
  readonly identityId: string;
  readonly email: string;
  readonly firstName: string;
  readonly lastName: string;
}

export function validateProvisionExternalUser(cmd: ProvisionExternalUserCommand): readonly DomainError[] {
  const v = new Validator();
  v.notEmpty("IdentityId", cmd.identityId).maxLength("IdentityId", cmd.identityId, 128);
  v.notEmpty("Email", cmd.email).maxLength("Email", cmd.email, 256);
  v.notEmpty("FirstName", cmd.firstName).maxLength("FirstName", cmd.firstName, 100);
  v.notEmpty("LastName", cmd.lastName).maxLength("LastName", cmd.lastName, 100);
  return v.errors;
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

    const created = User.createFromExternalIdentity({
      ...command,
      initialRole: Role.Customer,
      createdAtUtc: this.deps.clock(),
    });
    if (created.isFailure) {
      return Result.fail<string>(created.error);
    }

    try {
      await this.deps.db.runInTransaction((tx) => tx.insertUser(created.value));
      return Result.ok(created.value.id);
    } catch (error) {
      if (!isEmailConflict(error) && !isIdentityConflict(error)) throw error;
      // Concurrent first requests can hit either index. Only the same issuer and subject may share an account.
      const existing = await this.deps.db.findUserIdByIdentity(created.value.identityId);
      return existing ? Result.ok(existing) : Result.fail<string>(UserErrors.emailAlreadyInUse);
    }
  }
}
