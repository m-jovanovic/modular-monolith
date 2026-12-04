import { isValidUuid } from "../../../../../common/application/index.js";
import { type DomainError, Errors } from "../../../../../common/domain/index.js";
import type { UpdateUserProfileCommand } from "./command.js";

export function validateUpdateProfile(cmd: UpdateUserProfileCommand): readonly DomainError[] {
  const errors: DomainError[] = [];
  if (!isValidUuid(cmd.userId)) {
    errors.push(Errors.validationItem("UserId.Invalid", "Valid userId is required."));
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
