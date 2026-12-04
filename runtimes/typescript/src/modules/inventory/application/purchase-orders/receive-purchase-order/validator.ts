import { type DomainError, Errors } from "../../../../../common/domain/index.js";
import { validOrderQuantity } from "../../../domain/index.js";
import type { ReceivePurchaseOrderCommand } from "./command.js";

export function validateReceivePurchaseOrder(command: ReceivePurchaseOrderCommand): readonly DomainError[] {
  const errors: DomainError[] = [];
  if (!validOrderQuantity(command.quantity)) {
    errors.push(Errors.validationItem("Quantity.Invalid", "Quantity must be between 1 and 1,000,000."));
  }
  const length = typeof command.receiptReference === "string" ? [...command.receiptReference.trim()].length : 0;
  if (length < 1 || length > 100) {
    errors.push(Errors.validationItem("receiptReference.Invalid", "Receipt reference must be between 1 and 100 characters."));
  }
  return errors;
}
