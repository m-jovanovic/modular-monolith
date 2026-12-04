import { isValidEmail } from "../../../../../common/application/index.js";
import { type DomainError, Errors } from "../../../../../common/domain/index.js";
import type { RegisterUserCommand } from "./command.js";

export function validateRegisterUser(cmd: RegisterUserCommand): readonly DomainError[] {
  const errors: DomainError[] = [];
  if (!isValidEmail(cmd.email) || cmd.email.trim().length > 256) {
    errors.push(Errors.validationItem("Email.Invalid", "A valid email address (max 256 chars) is required."));
  }
  if (typeof cmd.password !== "string" || cmd.password.length < 8 || cmd.password.length > 128) {
    errors.push(
      Errors.validationItem("Password.Invalid", "Password must be between 8 and 128 characters."),
    );
  }
  if (typeof cmd.firstName !== "string" || cmd.firstName.trim().length === 0 || cmd.firstName.length > 100) {
    errors.push(
      Errors.validationItem("FirstName.Invalid", "First name is required and must be <= 100 characters."),
    );
  }
  if (typeof cmd.lastName !== "string" || cmd.lastName.trim().length === 0 || cmd.lastName.length > 100) {
    errors.push(
      Errors.validationItem("LastName.Invalid", "Last name is required and must be <= 100 characters."),
    );
  }
  return errors;
}
