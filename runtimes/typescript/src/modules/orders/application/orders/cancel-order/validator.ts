import { isValidUuid } from "../../../../../common/application/index.js";
import { type DomainError, Errors } from "../../../../../common/domain/index.js";
import type { CancelOrderCommand } from "./command.js";

export function validateCancelOrder(cmd: CancelOrderCommand): readonly DomainError[] {
  const errs: DomainError[] = [];
  if (!isValidUuid(cmd.orderId)) {
    errs.push(Errors.validationItem("OrderId.Invalid", "Valid orderId is required."));
  }
  if (typeof cmd.reason !== "string" || cmd.reason.length > 500) {
    errs.push(Errors.validationItem("Reason.Invalid", "Cancellation reason max 500 chars."));
  }
  return errs;
}
