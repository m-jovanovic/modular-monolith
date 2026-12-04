import { isValidUuid } from "../../../../../common/application/index.js";
import { type DomainError, Errors } from "../../../../../common/domain/index.js";
import { SLUG_OR_SKU_REGEX } from "../../abstractions/validation.js";
import type { CreateProductCommand } from "./command.js";

export function validateCreateProduct(cmd: CreateProductCommand): readonly DomainError[] {
  const errors: DomainError[] = [];
  if (!isValidUuid(cmd.categoryId)) {
    errors.push(Errors.validationItem("CategoryId.Invalid", "A valid categoryId UUID is required."));
  }
  if (
    typeof cmd.sku !== "string" ||
    cmd.sku.trim().length === 0 ||
    cmd.sku.length > 40 ||
    !SLUG_OR_SKU_REGEX.test(cmd.sku)
  ) {
    errors.push(
      Errors.validationItem(
        "Sku.Invalid",
        "SKU is required, max 40 chars, and may only contain alphanumeric characters and hyphens.",
      ),
    );
  }
  if (typeof cmd.name !== "string" || cmd.name.trim().length === 0 || cmd.name.length > 200) {
    errors.push(
      Errors.validationItem("Name.Invalid", "Product name is required and must be <= 200 characters."),
    );
  }
  if (typeof cmd.description !== "string" || cmd.description.length > 2000) {
    errors.push(
      Errors.validationItem("Description.Invalid", "Product description must be <= 2000 characters."),
    );
  }
  if (typeof cmd.unitPrice !== "number" || !Number.isFinite(cmd.unitPrice) || cmd.unitPrice <= 0) {
    errors.push(Errors.validationItem("UnitPrice.Invalid", "Unit price must be greater than 0."));
  }
  if (typeof cmd.currency !== "string" || cmd.currency.trim().length !== 3) {
    errors.push(Errors.validationItem("Currency.Invalid", "Currency must be a 3-letter ISO code."));
  }
  if (typeof cmd.weightGrams !== "number" || !Number.isInteger(cmd.weightGrams) || cmd.weightGrams <= 0) {
    errors.push(Errors.validationItem("WeightGrams.Invalid", "WeightGrams must be a positive integer."));
  }
  if (
    typeof cmd.initialStockQuantity !== "number" ||
    !Number.isInteger(cmd.initialStockQuantity) ||
    cmd.initialStockQuantity < 0
  ) {
    errors.push(
      Errors.validationItem("InitialStockQuantity.Invalid", "InitialStockQuantity must be >= 0."),
    );
  }
  if (
    typeof cmd.reorderThreshold !== "number" ||
    !Number.isInteger(cmd.reorderThreshold) ||
    cmd.reorderThreshold < 0
  ) {
    errors.push(Errors.validationItem("ReorderThreshold.Invalid", "ReorderThreshold must be >= 0."));
  }
  return errors;
}
