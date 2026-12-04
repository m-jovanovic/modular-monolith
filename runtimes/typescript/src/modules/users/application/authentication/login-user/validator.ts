import { isValidEmail } from "../../../../../common/application/index.js";
import { type DomainError, Errors } from "../../../../../common/domain/index.js";
import type { LoginUserCommand } from "./command.js";

export function validateLoginUser(cmd: LoginUserCommand): readonly DomainError[] {
  const errors: DomainError[] = [];
  if (!isValidEmail(cmd.email)) {
    errors.push(Errors.validationItem("Email.Invalid", "A valid email address is required."));
  }
  if (typeof cmd.password !== "string" || cmd.password.length === 0) {
    errors.push(Errors.validationItem("Password.Required", "Password is required."));
  }
  return errors;
}
