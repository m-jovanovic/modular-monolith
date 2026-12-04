import type { Hono } from "hono";
import { type CommandHandler, isValidUuid } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  parseJsonBody,
  requirePermission,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { CancelOrderCommand } from "../../application/index.js";
import { ORDERS_CREATE_PERMISSION, ORDERS_MANAGE_PERMISSION } from "../permissions.js";

export function registerCancelOrderEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly cancelOrderHandler: CommandHandler<CancelOrderCommand, void>;
  },
): void {
  router.post(
    "/api/orders/:id/cancel",
    requirePermission(ORDERS_CREATE_PERMISSION),
    async (c) => {
      const id = c.req.param("id");
      if (!isValidUuid(id)) {
        return c.body(null, 404);
      }

      const bodyResult = await parseJsonBody<{ reason?: string | null }>(c, true);
      if (bodyResult.isFailure) {
        return resultProblemResponse(c, bodyResult);
      }

      const principal = c.get("principal");
      if (!principal) return c.body(null, 401);
      const customerId = principal.permissions.has(ORDERS_MANAGE_PERMISSION) ? null : principal.userId;
      const result = await deps.cancelOrderHandler.handle({
        customerId,
        orderId: id,
        reason: bodyResult.value.reason ?? "Cancelled via API",
      });

      if (result.isFailure) {
        return resultProblemResponse(c, result);
      }
      return c.body(null, 204);
    },
  );
}
