import { Hono } from "hono";
import {
  type CommandHandler,
  type QueryHandler,
  isValidUuid,
} from "../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  parseJsonBody,
  requirePermission,
  resultProblemResponse,
} from "../../../common/presentation/index.js";
import type {
  ConfirmShipmentDeliveryCommand,
  DispatchShipmentCommand,
  GetShipmentByIdQuery,
  GetShipmentsQuery,
  MarkShipmentPackedCommand,
  ShipmentResponse,
  StartShipmentPickingCommand,
} from "../application/index.js";

export interface ShipmentsEndpointsDeps {
  readonly getShipmentsHandler: QueryHandler<GetShipmentsQuery, readonly ShipmentResponse[]>;
  readonly getShipmentByIdHandler: QueryHandler<GetShipmentByIdQuery, ShipmentResponse>;
  readonly startPickingHandler: CommandHandler<StartShipmentPickingCommand, void>;
  readonly markPackedHandler: CommandHandler<MarkShipmentPackedCommand, void>;
  readonly dispatchHandler: CommandHandler<DispatchShipmentCommand, void>;
  readonly confirmDeliveryHandler: CommandHandler<ConfirmShipmentDeliveryCommand, void>;
}

export function createShipmentsRouter(deps: ShipmentsEndpointsDeps): Hono<OrbitHttpEnv> {
  const router = new Hono<OrbitHttpEnv>();

  router.get("/api/shipments", requirePermission("shipments:read"), async (c) => {
    const status = c.req.query("status") ?? null;
    const result = await deps.getShipmentsHandler.handle({ status });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });

  router.get("/api/shipments/:id", requirePermission("shipments:read"), async (c) => {
    const id = c.req.param("id");
    if (!isValidUuid(id)) {
      return c.body(null, 404);
    }
    const result = await deps.getShipmentByIdHandler.handle({ shipmentId: id });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });

  router.post(
    "/api/shipments/:id/start-picking",
    requirePermission("shipments:manage"),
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

  router.post("/api/shipments/:id/pack", requirePermission("shipments:manage"), async (c) => {
    const id = c.req.param("id");
    if (!isValidUuid(id)) {
      return c.body(null, 404);
    }
    const result = await deps.markPackedHandler.handle({ shipmentId: id });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.body(null, 204);
  });

  router.post("/api/shipments/:id/dispatch", requirePermission("shipments:manage"), async (c) => {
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
  });

  router.post("/api/shipments/:id/deliver", requirePermission("shipments:manage"), async (c) => {
    const id = c.req.param("id");
    if (!isValidUuid(id)) {
      return c.body(null, 404);
    }
    const result = await deps.confirmDeliveryHandler.handle({ shipmentId: id });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.body(null, 204);
  });

  return router;
}
