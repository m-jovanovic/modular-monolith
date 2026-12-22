import { type UsersDb, type UsersTransaction } from "../database/users-db.js";
import { type Argon2idPasswordHasher } from "../../../common/auth/crypto.js";
import { Result } from "../../../common/domain/index.js";
import { Role, UserErrors } from "../domain/index.js";
import { type RegisterUserCommandHandler } from "./register-user.js";

/** The operator's configuration. No endpoint sends it. */
export interface CreateFirstAdminCommand {
  readonly email: string;
  readonly password: string;
}

/**
 * Gives a new installation its first administrator. It does nothing once any active user has the Admin role, so the
 * configuration can stay in place.
 */
export class CreateFirstAdminCommandHandler {
  public constructor(
    private readonly deps: {
  db: UsersDb;
  registerUserHandler: RegisterUserCommandHandler;
  passwordHasher: Argon2idPasswordHasher;
},
  ) {}

  /** True when it created or promoted the administrator, false when there already is one. */
  public async handle(command: CreateFirstAdminCommand): Promise<Result<boolean>> {
    if (await this.deps.db.runInTransaction((tx) => tx.adminExists())) {
      return Result.ok(false);
    }

    const registered = await this.deps.registerUserHandler.handleWithRole(
      { email: command.email, password: command.password, firstName: "First", lastName: "Administrator" },
      Role.Admin,
    );
    if (registered.isSuccess) {
      return Result.ok(true);
    }
    if (registered.error.code !== UserErrors.emailAlreadyInUse.code) {
      return Result.fail<boolean>(registered.error);
    }

    // Registration is open and emails are not verified, so the email alone proves nothing. Only an account that
    // also has the configured password belongs to the operator.
    const user = await this.deps.db.findUserByEmail(command.email.trim().toLowerCase());
    if (!user?.isActive || !user.passwordHash || !(await this.deps.passwordHasher.verify(command.password, user.passwordHash))) {
      return Result.fail<boolean>(UserErrors.firstAdminEmailTaken);
    }
    await this.deps.db.runInTransaction((tx) => promoteToAdmin(tx, user.id));
    return Result.ok(true);
  }
}

/** Replaces an active user's roles with Admin. The row stays locked until commit. */
export async function promoteToAdmin(tx: UsersTransaction, userId: string): Promise<void> {
  const user = await tx.getUser(userId);
  if (user?.isActive) {
    user.setSingleRole(Role.Admin);
    await tx.replaceRoles(user);
  }
}
