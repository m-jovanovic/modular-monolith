import { type DomainError, Errors } from "../../../../common/domain/index.js";

export const UserErrors = {
  notFound(userId: string): DomainError {
    return Errors.notFound("Users.NotFound", `The user with identifier '${userId}' was not found.`);
  },
  emailAlreadyInUse: Errors.conflict(
    "Users.EmailAlreadyInUse",
    "The specified email address is already registered.",
  ),
  /** The configured email belongs to an account with another password, or to a deactivated one. */
  firstAdminEmailTaken: Errors.conflict(
    "Users.FirstAdminEmailTaken",
    "The first administrator's email is already registered with a different password or is deactivated.",
  ),
  invalidCredentials: Errors.problem("Users.InvalidCredentials", "Invalid email or password."),
  /** The change would leave nobody who can manage users. */
  lastAdministrator: Errors.conflict("Users.LastAdministrator", "At least one active administrator must remain."),
  deactivated: Errors.problem("Users.Deactivated", "This user account has been deactivated."),
  invalidRole(roleName: string): DomainError {
    return Errors.problem("Users.InvalidRole", `The role '${roleName}' is not recognized.`);
  },
  localAuthDisabledRegister: Errors.problem(
    "Users.LocalAuthDisabled",
    "Local password registration is disabled when Authentication:Mode is set to 'Oidc'. Authenticate via your configured Identity Provider.",
  ),
  localAuthDisabledLogin: Errors.problem(
    "Users.LocalAuthDisabled",
    "Local password login is disabled when Authentication:Mode is set to 'Oidc'. Obtain a bearer token from your configured Identity Provider.",
  ),
} as const;
