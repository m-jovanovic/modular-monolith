import { ShipmentsDb } from "../database/shipments-db.js";
import { type Clock, isValidUuid } from "../../../common/application/index.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import { ShipmentErrors } from "../domain/index.js";
import type { Hono } from "hono";
import { type OrbitHttpEnv, requirePermission, resultProblemResponse } from "../../../common/presentation/index.js";
import { SHIPMENTS_MANAGE_PERMISSION } from "./permissions.js";

export interface StartShipmentPickingCommand {
  readonly shipmentId: string;
}

export function validateStartShipmentPicking(
  cmd: StartShipmentPickingCommand,
): readonly DomainError[] {
  return isValidUuid(cmd.shipmentId)
    ? []
    : [Errors.validationItem("ShipmentId.Invalid", "Valid shipmentId is required.")];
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

    return this.deps.db.runInTransaction(async (repo) => {
      const shipment = await repo.getById(command.shipmentId);
      if (!shipment) {
        return Result.fail(ShipmentErrors.notFound(command.shipmentId));
      }
      const res = shipment.startPicking(this.deps.clock.utcNow());
      if (res.isFailure) {
        return res;
      }
      await repo.update(shipment);
      return Result.ok();
    });
  }
}

export function registerStartShipmentPickingEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly startPickingHandler: StartShipmentPickingCommandHandler;
  },
): void {
  router.post(
    "/api/shipments/:id/start-picking",
    requirePermission(SHIPMENTS_MANAGE_PERMISSION),
    async (c) => {
      const id = c.req.param("id");
      if (!isValidUuid(id)) {
        return c.body(null, 404);
      }
      const result = await deps.startPickingHandler.handle({ shipmentId: id });
      if (result.isFailure) {
        return resultProblemResponse(c, result);
      }
      return c.body(null, 204);
    },
  );
}
