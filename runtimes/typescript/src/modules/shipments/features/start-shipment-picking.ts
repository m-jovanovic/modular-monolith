import { ShipmentsDb } from "../database/shipments-db.js";
import { type Clock, type DomainEventHandler, Validator } from "../../../common/kernel.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import { type ShipmentFulfilmentStartedDomainEvent } from "../domain/index.js";
import { createShipmentFulfilmentStartedIntegrationEvent } from "../contracts/shipment-fulfilment-started-integration-event.js";
import { type IEventBus, publishAs } from "../../../common/event-bus/events.js";
import type { Hono } from "hono";
import { type AppHttpEnv, noContent, requirePermission, uuidParam } from "../../../common/web/api-results.js";
import { SHIPMENTS_MANAGE_PERMISSION } from "./permissions.js";

export interface StartShipmentPickingCommand {
  readonly shipmentId: string;
}

export function validateStartShipmentPicking(cmd: StartShipmentPickingCommand): readonly DomainError[] {
  const v = new Validator();
  v.notEmptyUuid("ShipmentId", cmd.shipmentId);
  return v.errors;
}

export class StartShipmentPickingCommandHandler {
  public constructor(
    private readonly deps: {
      db: ShipmentsDb;
      clock: Clock;
    },
  ) {}

  public async handle(command: StartShipmentPickingCommand): Promise<Result<void>> {
    const failures = validateStartShipmentPicking(command);
    if (failures.length > 0) {
      return Result.fail<void>(Errors.validation(failures));
    }

    return this.deps.db.changeShipment(command.shipmentId, (shipment) => shipment.startPicking(this.deps.clock()));
  }
}

export function registerStartShipmentPickingEndpoint(
  router: Hono<AppHttpEnv>,
  deps: {
    readonly startPickingHandler: StartShipmentPickingCommandHandler;
  },
): void {
  router.post(
    "/api/shipments/:id/start-picking",
    requirePermission(SHIPMENTS_MANAGE_PERMISSION),
    uuidParam("id"),
    async (c) => {
      const id = c.req.param("id");
      const result = await deps.startPickingHandler.handle({ shipmentId: id });
      return noContent(c, result);
    },
  );
}

export function createShipmentFulfilmentStartedDomainEventHandler(deps: { eventBus: IEventBus }): DomainEventHandler<ShipmentFulfilmentStartedDomainEvent> {
  return publishAs(deps.eventBus, "Shipments.ShipmentFulfilmentStartedDomainEvent", (domainEvent) =>
    createShipmentFulfilmentStartedIntegrationEvent({
      id: domainEvent.id,
      occurredOnUtc: domainEvent.occurredOnUtc,
      shipmentId: domainEvent.shipmentId,
      shipmentNumber: domainEvent.shipmentNumber,
      orderId: domainEvent.orderId,
    }),
  );
}
