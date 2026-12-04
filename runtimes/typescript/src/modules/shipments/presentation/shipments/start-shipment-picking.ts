import type { Hono } from "hono";
import { type CommandHandler, isValidUuid } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  requirePermission,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { StartShipmentPickingCommand } from "../../application/index.js";
import { SHIPMENTS_MANAGE_PERMISSION } from "../permissions.js";

export function registerStartShipmentPickingEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly startPickingHandler: CommandHandler<StartShipmentPickingCommand, void>;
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
