import { type DomainError, Errors } from "../../../../common/domain/index.js";
import type { ShipmentStatus } from "./shipment-status.js";

export const ShipmentErrors = {
  notFound(shipmentId: string): DomainError {
    return Errors.notFound("Shipments.NotFound", `Shipment '${shipmentId}' was not found.`);
  },
  invalidTransition(current: ShipmentStatus, action: string): DomainError {
    return Errors.conflict(
      "Shipments.InvalidTransition",
      `Cannot perform '${action}' when shipment is in status '${current}'.`,
    );
  },
} as const;
