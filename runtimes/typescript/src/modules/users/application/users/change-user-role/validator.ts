import { isValidUuid } from "../../../../../common/application/index.js";
import { type DomainError, Errors } from "../../../../../common/domain/index.js";
import type { ChangeUserRoleCommand } from "./command.js";

export function validateChangeRole(cmd: ChangeUserRoleCommand): readonly DomainError[] {
  const errors: DomainError[] = [];
  if (!isValidUuid(cmd.userId)) {
    errors.push(Errors.validationItem("UserId.Invalid", "Valid userId is required."));
  }
  if (typeof cmd.roleName !== "string" || cmd.roleName.trim().length === 0 || cmd.roleName.length > 50) {
    errors.push(Errors.validationItem("RoleName.Invalid", "Role name is required (max 50 chars)."));
  }
  return errors;
}
