import type { Hono } from "hono";
import { type CommandHandler, isValidUuid } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  parseJsonBody,
  requirePermission,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { DispatchShipmentCommand } from "../../application/index.js";
import { SHIPMENTS_MANAGE_PERMISSION } from "../permissions.js";

export function registerDispatchShipmentEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly dispatchHandler: CommandHandler<DispatchShipmentCommand, void>;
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
