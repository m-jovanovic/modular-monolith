import { isValidUuid } from "../../../../../common/application/index.js";
import { type DomainError, Errors } from "../../../../../common/domain/index.js";
import type { UpdateProductDetailsCommand } from "./command.js";

export function validateUpdateProductDetails(
  cmd: UpdateProductDetailsCommand,
): readonly DomainError[] {
  const errs: DomainError[] = [];
  if (!isValidUuid(cmd.productId)) {
    errs.push(Errors.validationItem("ProductId.Invalid", "Valid productId is required."));
  }
  if (typeof cmd.name !== "string" || cmd.name.trim().length === 0 || cmd.name.length > 200) {
    errs.push(Errors.validationItem("Name.Invalid", "Name is required (max 200 chars)."));
  }
  if (typeof cmd.description !== "string" || cmd.description.length > 2000) {
    errs.push(Errors.validationItem("Description.Invalid", "Description max 2000 chars."));
  }
  if (typeof cmd.weightGrams !== "number" || !Number.isInteger(cmd.weightGrams) || cmd.weightGrams <= 0) {
    errs.push(Errors.validationItem("WeightGrams.Invalid", "WeightGrams must be > 0."));
  }
  return errs;
}
