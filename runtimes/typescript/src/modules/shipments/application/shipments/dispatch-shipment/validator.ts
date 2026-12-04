import { isValidUuid } from "../../../../../common/application/index.js";
import { type DomainError, Errors } from "../../../../../common/domain/index.js";
import type { DispatchShipmentCommand } from "./command.js";

export function validateDispatchShipment(cmd: DispatchShipmentCommand): readonly DomainError[] {
  const errs: DomainError[] = [];
  if (!isValidUuid(cmd.shipmentId)) {
    errs.push(Errors.validationItem("ShipmentId.Invalid", "Valid shipmentId is required."));
  }
  if (typeof cmd.carrier !== "string" || cmd.carrier.trim().length === 0 || cmd.carrier.length > 80) {
    errs.push(
      Errors.validationItem("Carrier.Invalid", "Carrier is required and must be <= 80 chars."),
    );
  }
  if (
    cmd.trackingCode !== undefined &&
    cmd.trackingCode !== null &&
    cmd.trackingCode.length > 80
  ) {
    errs.push(
      Errors.validationItem("TrackingCode.Invalid", "Tracking code must be <= 80 chars."),
    );
  }
  return errs;
}
