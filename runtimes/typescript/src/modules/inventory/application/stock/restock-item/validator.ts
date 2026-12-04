import { isValidUuid } from "../../../../../common/application/index.js";
import { type DomainError, Errors } from "../../../../../common/domain/index.js";
import type { RestockItemCommand } from "./command.js";

export function validateRestockItem(cmd: RestockItemCommand): readonly DomainError[] {
  const errs: DomainError[] = [];
  if (!isValidUuid(cmd.productId)) {
    errs.push(Errors.validationItem("ProductId.Invalid", "Valid productId is required."));
  }
  if (typeof cmd.quantity !== "number" || !Number.isInteger(cmd.quantity) || cmd.quantity <= 0) {
    errs.push(Errors.validationItem("Quantity.Invalid", "Restock quantity must be > 0."));
  }
  if (typeof cmd.reference !== "string" || cmd.reference.length > 250) {
    errs.push(Errors.validationItem("Reference.Invalid", "Reference must be <= 250 chars."));
  }
  return errs;
}
