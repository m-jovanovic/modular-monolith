import { isEmailConflict, isIdentityConflict, UsersDb } from "../database/users-db.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import { type Clock, Validator } from "../../../common/kernel.js";
import { Role, User, UserErrors } from "../domain/index.js";
import { promoteToAdmin } from "./create-first-admin.js";

export interface ProvisionExternalUserCommand {
  readonly identityId: string;
  readonly email: string;
  readonly firstName: string;
  readonly lastName: string;
  /** Asks for the Admin role, which is granted only while there is no administrator. */
  readonly firstAdmin?: boolean;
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

    const { db } = this.deps;
    const becomesAdmin = command.firstAdmin === true && !(await db.runInTransaction((tx) => tx.adminExists()));
    const known = becomesAdmin ? await db.findUserIdByIdentity(command.identityId.trim()) : null;
    if (known) {
      await db.runInTransaction((tx) => promoteToAdmin(tx, known));
      return Result.ok(known);
    }

    const created = User.createFromExternalIdentity({
      ...command,
      initialRole: becomesAdmin ? Role.Admin : Role.Customer,
      createdAtUtc: this.deps.clock(),
    });
    if (created.isFailure) {
      return Result.fail<string>(created.error);
    }

    try {
      await db.runInTransaction((tx) => tx.insertUser(created.value));
      return Result.ok(created.value.id);
    } catch (error) {
      if (!isEmailConflict(error) && !isIdentityConflict(error)) throw error;
      // Concurrent first requests can hit either index. Only the same issuer and subject may share an account.
      const existing = await db.findUserIdByIdentity(created.value.identityId);
      return existing ? Result.ok(existing) : Result.fail<string>(UserErrors.emailAlreadyInUse);
    }
  }
}
