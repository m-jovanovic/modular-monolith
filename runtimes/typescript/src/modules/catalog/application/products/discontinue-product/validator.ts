import { isValidUuid } from "../../../../../common/application/index.js";
import { type DomainError, Errors } from "../../../../../common/domain/index.js";
import type { DiscontinueProductCommand } from "./command.js";

export function validateDiscontinueProduct(
  cmd: DiscontinueProductCommand,
): readonly DomainError[] {
  return isValidUuid(cmd.productId)
    ? []
    : [Errors.validationItem("ProductId.Invalid", "Valid productId is required.")];
}
