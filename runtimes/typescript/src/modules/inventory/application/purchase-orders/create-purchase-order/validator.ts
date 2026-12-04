import { isValidUuid } from "../../../../../common/application/index.js";
import { type DomainError, Errors } from "../../../../../common/domain/index.js";
import { validOrderQuantity } from "../../../domain/index.js";
import type { CreatePurchaseOrderCommand } from "./command.js";

export function validateCreatePurchaseOrder(command: CreatePurchaseOrderCommand): readonly DomainError[] {
  const errors: DomainError[] = [];
  if (!isValidUuid(command.productId) || command.productId.trim() === "00000000-0000-0000-0000-000000000000") {
    errors.push(Errors.validationItem("ProductId.Invalid", "A valid productId is required."));
  }
  if (!validOrderQuantity(command.quantity)) {
    errors.push(Errors.validationItem("Quantity.Invalid", "Quantity must be between 1 and 1,000,000."));
  }
  if (typeof command.supplier !== "string" || !command.supplier.trim() || command.supplier.trim().length > 120) {
    errors.push(Errors.validationItem("supplier.Invalid", "Supplier must be between 1 and 120 characters."));
  }
  return errors;
}
