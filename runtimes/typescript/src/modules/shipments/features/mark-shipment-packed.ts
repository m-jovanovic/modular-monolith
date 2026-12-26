import { ShipmentsDb } from "../database/shipments-db.js";
import { type Clock, Validator } from "../../../common/kernel.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import type { Hono } from "hono";
import { type AppHttpEnv, noContent, requirePermission, uuidParam } from "../../../common/web/api-results.js";
import { SHIPMENTS_MANAGE_PERMISSION } from "./permissions.js";

export interface MarkShipmentPackedCommand {
  readonly shipmentId: string;
}

export function validateMarkShipmentPacked(cmd: MarkShipmentPackedCommand): readonly DomainError[] {
  const v = new Validator();
  v.notEmptyUuid("ShipmentId", cmd.shipmentId);
  return v.errors;
}

export class MarkShipmentPackedCommandHandler {
  public constructor(
    private readonly deps: {
      db: ShipmentsDb;
      clock: Clock;
    },
  ) {}

  public async handle(command: MarkShipmentPackedCommand): Promise<Result<void>> {
    const failures = validateMarkShipmentPacked(command);
    if (failures.length > 0) {
      return Result.fail<void>(Errors.validation(failures));
    }

    return this.deps.db.changeShipment(command.shipmentId, (shipment) => shipment.markPacked(this.deps.clock()));
  }
}

export function registerMarkShipmentPackedEndpoint(
  router: Hono<AppHttpEnv>,
  deps: {
    readonly markPackedHandler: MarkShipmentPackedCommandHandler;
  },
): void {
  router.post(
    "/api/shipments/:id/pack",
    requirePermission(SHIPMENTS_MANAGE_PERMISSION),
    uuidParam("id"),
    async (c) => {
      const id = c.req.param("id");
      const result = await deps.markPackedHandler.handle({ shipmentId: id });
      return noContent(c, result);
    },
  );
}
