import type { Hono } from "hono";
import { type QueryHandler, isValidUuid } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  requirePermission,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { GetShipmentByIdQuery, ShipmentResponse } from "../../application/index.js";
import { SHIPMENTS_MANAGE_PERMISSION, SHIPMENTS_READ_PERMISSION } from "../permissions.js";

export function registerGetShipmentByIdEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly getShipmentByIdHandler: QueryHandler<GetShipmentByIdQuery, ShipmentResponse>;
  },
): void {
  router.get("/api/shipments/:id", requirePermission(SHIPMENTS_READ_PERMISSION), async (c) => {
    const id = c.req.param("id");
    if (!isValidUuid(id)) {
      return c.body(null, 404);
    }
    const principal = c.get("principal");
    if (!principal) return c.body(null, 401);
    const customerId = principal.permissions.has(SHIPMENTS_MANAGE_PERMISSION) ? null : principal.userId;
    const result = await deps.getShipmentByIdHandler.handle({ customerId, shipmentId: id });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });
}
