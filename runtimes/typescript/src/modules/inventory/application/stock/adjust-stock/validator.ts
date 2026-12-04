import { isValidUuid } from "../../../../../common/application/index.js";
import { type DomainError, Errors } from "../../../../../common/domain/index.js";
import type { AdjustStockCommand } from "./command.js";

export function validateAdjustStock(cmd: AdjustStockCommand): readonly DomainError[] {
  const errs: DomainError[] = [];
  if (!isValidUuid(cmd.productId)) {
    errs.push(Errors.validationItem("ProductId.Invalid", "Valid productId is required."));
  }
  if (typeof cmd.quantityDelta !== "number" || !Number.isInteger(cmd.quantityDelta)) {
    errs.push(Errors.validationItem("QuantityDelta.Invalid", "QuantityDelta must be an integer."));
  }
  if (typeof cmd.reason !== "string" || cmd.reason.trim().length === 0 || cmd.reason.length > 250) {
    errs.push(Errors.validationItem("Reason.Invalid", "Reason is required (max 250 chars)."));
  }
  return errs;
}
