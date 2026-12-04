import { type DomainError, Errors } from "../../../../../common/domain/index.js";
import type { ProvisionExternalUserCommand } from "./command.js";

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
