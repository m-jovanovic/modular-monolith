import { isValidUuid } from "../../../../../common/application/index.js";
import { type DomainError, Errors } from "../../../../../common/domain/index.js";
import type { PublishProductCommand } from "./command.js";

export function validatePublishProduct(cmd: PublishProductCommand): readonly DomainError[] {
  return isValidUuid(cmd.productId)
    ? []
    : [Errors.validationItem("ProductId.Invalid", "Valid productId is required.")];
}
