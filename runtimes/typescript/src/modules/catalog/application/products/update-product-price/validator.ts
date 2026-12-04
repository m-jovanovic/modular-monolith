import { isValidUuid } from "../../../../../common/application/index.js";
import { type DomainError, Errors } from "../../../../../common/domain/index.js";
import type { UpdateProductPriceCommand } from "./command.js";

export function validateUpdateProductPrice(
  cmd: UpdateProductPriceCommand,
): readonly DomainError[] {
  const errs: DomainError[] = [];
  if (!isValidUuid(cmd.productId)) {
    errs.push(Errors.validationItem("ProductId.Invalid", "Valid productId is required."));
  }
  if (typeof cmd.unitPrice !== "number" || !Number.isFinite(cmd.unitPrice) || cmd.unitPrice <= 0) {
    errs.push(Errors.validationItem("UnitPrice.Invalid", "Unit price must be > 0."));
  }
  return errs;
}
