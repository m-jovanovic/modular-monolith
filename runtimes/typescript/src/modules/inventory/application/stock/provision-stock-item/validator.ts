import { isValidUuid } from "../../../../../common/application/index.js";
import { type DomainError, Errors } from "../../../../../common/domain/index.js";
import type { ProvisionStockItemCommand } from "./command.js";

export function validateProvisionStockItem(
  cmd: ProvisionStockItemCommand,
): readonly DomainError[] {
  const errs: DomainError[] = [];
  if (!isValidUuid(cmd.productId)) {
    errs.push(Errors.validationItem("ProductId.Invalid", "Valid productId is required."));
  }
  if (!cmd.sku || cmd.sku.trim().length === 0) {
    errs.push(Errors.validationItem("Sku.Invalid", "SKU is required."));
  }
  if (!cmd.productName || cmd.productName.trim().length === 0) {
    errs.push(Errors.validationItem("ProductName.Invalid", "ProductName is required."));
  }
  if (cmd.initialQuantity < 0) {
    errs.push(Errors.validationItem("InitialQuantity.Invalid", "InitialQuantity must be >= 0."));
  }
  if (cmd.reorderThreshold < 0) {
    errs.push(Errors.validationItem("ReorderThreshold.Invalid", "ReorderThreshold must be >= 0."));
  }
  return errs;
}
