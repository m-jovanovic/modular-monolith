import { isValidUuid } from "../../../../../common/application/index.js";
import { type DomainError, Errors } from "../../../../../common/domain/index.js";
import type { ConfirmShipmentDeliveryCommand } from "./command.js";

export function validateConfirmShipmentDelivery(
  cmd: ConfirmShipmentDeliveryCommand,
): readonly DomainError[] {
  return isValidUuid(cmd.shipmentId)
    ? []
    : [Errors.validationItem("ShipmentId.Invalid", "Valid shipmentId is required.")];
}
