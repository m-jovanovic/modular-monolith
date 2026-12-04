import type { Hono } from "hono";
import type { QueryHandler } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  requirePermission,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { GetShipmentsQuery, ShipmentResponse } from "../../application/index.js";
import { SHIPMENTS_READ_PERMISSION } from "../permissions.js";

export function registerGetShipmentsEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly getShipmentsHandler: QueryHandler<GetShipmentsQuery, readonly ShipmentResponse[]>;
  },
): void {
  router.get("/api/shipments", requirePermission(SHIPMENTS_READ_PERMISSION), async (c) => {
    const status = c.req.query("status") ?? null;
    const result = await deps.getShipmentsHandler.handle({ status });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });
}
