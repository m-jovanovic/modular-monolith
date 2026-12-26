import { ShipmentsDb } from "../database/shipments-db.js";
import { type Clock, type DomainEventHandler, Validator } from "../../../common/kernel.js";
import { type IEventBus, publishAs } from "../../../common/event-bus/events.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import { type ShipmentDispatchedDomainEvent } from "../domain/index.js";
import { createShipmentDispatchedIntegrationEvent } from "../contracts/shipment-dispatched-integration-event.js";
import type { Hono } from "hono";
import { type AppHttpEnv, noContent, parseJsonBody, requirePermission, resultProblemResponse, uuidParam } from "../../../common/web/api-results.js";
import { SHIPMENTS_MANAGE_PERMISSION } from "./permissions.js";

export interface DispatchShipmentCommand {
  readonly shipmentId: string;
  readonly carrier: string;
  readonly trackingCode?: string | null;
}

export function validateDispatchShipment(cmd: DispatchShipmentCommand): readonly DomainError[] {
  const v = new Validator();
  v.notEmptyUuid("ShipmentId", cmd.shipmentId);
  v.notEmpty("Carrier", cmd.carrier).maxLength("Carrier", cmd.carrier, 80);
  v.maxLength("TrackingCode", cmd.trackingCode, 80);
  v.maxLength("TrackingCode", cmd.trackingCode?.trim().toUpperCase(), 80);
  return v.errors;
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

    return this.deps.db.changeShipment(command.shipmentId, (shipment) => shipment.dispatch(command.carrier, command.trackingCode, this.deps.clock()));
  }
}

export function createShipmentDispatchedDomainEventHandler(deps: { eventBus: IEventBus }): DomainEventHandler<ShipmentDispatchedDomainEvent> {
  return publishAs(deps.eventBus, "Shipments.ShipmentDispatchedDomainEvent", (domainEvent) =>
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
    uuidParam("id"),
    async (c) => {
      const id = c.req.param("id");
      const bodyResult = await parseJsonBody<{
        carrier?: string;
        trackingCode?: string | null;
      }>(c, { carrier: "string", trackingCode: "string" });
      if (bodyResult.isFailure) {
        return resultProblemResponse(c, bodyResult);
      }

      const result = await deps.dispatchHandler.handle({
        shipmentId: id,
        carrier: bodyResult.value.carrier ?? "",
        trackingCode: bodyResult.value.trackingCode ?? null,
      });
      return noContent(c, result);
    },
  );
}
