import { ShipmentsDb } from "../database/shipments-db.js";
import { type Clock, type DomainEventHandler, isValidUuid } from "../../../common/kernel.js";
import { type IEventBus } from "../../../common/event-bus/events.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import { type ShipmentDispatchedDomainEvent, ShipmentErrors } from "../domain/index.js";
import { createShipmentDispatchedIntegrationEvent } from "../contracts/shipment-dispatched-integration-event.js";
import type { Hono } from "hono";
import { type AppHttpEnv, parseJsonBody, requirePermission, resultProblemResponse } from "../../../common/web/api-results.js";
import { SHIPMENTS_MANAGE_PERMISSION } from "./permissions.js";

export interface DispatchShipmentCommand {
  readonly shipmentId: string;
  readonly carrier: string;
  readonly trackingCode?: string | null;
}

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

export class DispatchShipmentCommandHandler {
  public constructor(
    private readonly deps: {
  db: ShipmentsDb;
  clock: Clock;
},
  ) {}

  public async handle(command: DispatchShipmentCommand): Promise<Result<void>> {
    const failures = validateDispatchShipment(command);
    if (failures.length > 0) {
      return Result.fail<void>(Errors.validation(failures));
    }

    return this.deps.db.runInTransaction(async (tx) => {
      const shipment = await tx.getShipment(command.shipmentId);
      if (!shipment) {
        return Result.fail(ShipmentErrors.notFound(command.shipmentId));
      }
      const res = shipment.dispatch(command.carrier, command.trackingCode, this.deps.clock());
      if (res.isFailure) {
        return res;
      }
      await tx.updateShipment(shipment);
      return Result.ok();
    });
  }
}

export function createShipmentDispatchedDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<ShipmentDispatchedDomainEvent> {
  return {
    handlerName: "Shipments.ShipmentDispatchedDomainEventHandler",
    eventType: "Shipments.ShipmentDispatchedDomainEvent",
    async handle(domainEvent: ShipmentDispatchedDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createShipmentDispatchedIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          shipmentId: domainEvent.shipmentId,
          shipmentNumber: domainEvent.shipmentNumber,
          orderId: domainEvent.orderId,
          carrier: domainEvent.carrier,
          trackingCode: domainEvent.trackingCode,
        }),
      );
    },
  };
}

export function registerDispatchShipmentEndpoint(
  router: Hono<AppHttpEnv>,
  deps: {
    readonly dispatchHandler: DispatchShipmentCommandHandler;
  },
): void {
  router.post(
    "/api/shipments/:id/dispatch",
    requirePermission(SHIPMENTS_MANAGE_PERMISSION),
    async (c) => {
      const id = c.req.param("id");
      if (!isValidUuid(id)) {
        return c.body(null, 404);
      }

      const bodyResult = await parseJsonBody<{
        carrier?: string;
        trackingCode?: string | null;
      }>(c);
      if (bodyResult.isFailure) {
        return resultProblemResponse(c, bodyResult);
      }

      const result = await deps.dispatchHandler.handle({
        shipmentId: id,
        carrier: bodyResult.value.carrier ?? "",
        trackingCode: bodyResult.value.trackingCode ?? null,
      });
      if (result.isFailure) {
        return resultProblemResponse(c, result);
      }
      return c.body(null, 204);
    },
  );
}
