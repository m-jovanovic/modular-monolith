import { type DomainError, Errors } from "../../../../../common/domain/index.js";
import { SLUG_OR_SKU_REGEX } from "../../abstractions/validation.js";
import type { CreateCategoryCommand } from "./command.js";

export function validateCreateCategory(cmd: CreateCategoryCommand): readonly DomainError[] {
  const errors: DomainError[] = [];
  if (
    typeof cmd.slug !== "string" ||
    cmd.slug.trim().length === 0 ||
    cmd.slug.length > 80 ||
    !SLUG_OR_SKU_REGEX.test(cmd.slug)
  ) {
    errors.push(
      Errors.validationItem(
        "Slug.Invalid",
        "Category slug is required, max 80 chars, and may only contain alphanumeric characters and hyphens.",
      ),
    );
  }
  if (typeof cmd.name !== "string" || cmd.name.trim().length === 0 || cmd.name.length > 120) {
    errors.push(
      Errors.validationItem("Name.Invalid", "Category name is required and must be <= 120 characters."),
    );
  }
  if (typeof cmd.description !== "string" || cmd.description.length > 500) {
    errors.push(
      Errors.validationItem("Description.Invalid", "Category description must be <= 500 characters."),
    );
  }
  return errors;
}
