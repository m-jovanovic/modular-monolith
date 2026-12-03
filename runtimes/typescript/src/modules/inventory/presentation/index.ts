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
  AdjustStockCommand,
  GetStockByProductQuery,
  GetStockItemsQuery,
  GetStockMovementsQuery,
  RestockItemCommand,
  StockItemResponse,
  StockMovementResponse,
} from "../application/index.js";

export interface InventoryEndpointsDeps {
  readonly getStockItemsHandler: QueryHandler<GetStockItemsQuery, readonly StockItemResponse[]>;
  readonly getStockByProductHandler: QueryHandler<GetStockByProductQuery, StockItemResponse>;
  readonly restockItemHandler: CommandHandler<RestockItemCommand, void>;
  readonly adjustStockHandler: CommandHandler<AdjustStockCommand, void>;
  readonly getStockMovementsHandler: QueryHandler<
    GetStockMovementsQuery,
    readonly StockMovementResponse[]
  >;
}

export function createInventoryRouter(deps: InventoryEndpointsDeps): Hono<OrbitHttpEnv> {
  const router = new Hono<OrbitHttpEnv>();

  router.get("/api/inventory/stock", async (c) => {
    const lowStockRaw = (c.req.query("lowStockOnly") ?? "false").trim().toLowerCase();
    const lowStockOnly = lowStockRaw === "true" || lowStockRaw === "1";

    const result = await deps.getStockItemsHandler.handle({ lowStockOnly });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });

  router.get("/api/inventory/stock/:productId", async (c) => {
    const productId = c.req.param("productId");
    if (!isValidUuid(productId)) {
      return c.body(null, 404);
    }

    const result = await deps.getStockByProductHandler.handle({ productId });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });

  router.post(
    "/api/inventory/stock/:productId/restock",
    requirePermission("inventory:modify"),
    async (c) => {
      const productId = c.req.param("productId");
      if (!isValidUuid(productId)) {
        return c.body(null, 404);
      }

      const bodyResult = await parseJsonBody<{
        quantity?: number;
        reference?: string | null;
      }>(c);
      if (bodyResult.isFailure) {
        return resultProblemResponse(c, bodyResult);
      }

      const result = await deps.restockItemHandler.handle({
        productId,
        quantity:
          typeof bodyResult.value.quantity === "number"
            ? bodyResult.value.quantity
            : Number(bodyResult.value.quantity),
        reference: bodyResult.value.reference ?? "",
      });

      if (result.isFailure) {
        return resultProblemResponse(c, result);
      }
      return c.body(null, 204);
    },
  );

  router.put(
    "/api/inventory/stock/:productId/adjust",
    requirePermission("inventory:modify"),
    async (c) => {
      const productId = c.req.param("productId");
      if (!isValidUuid(productId)) {
        return c.body(null, 404);
      }

      const bodyResult = await parseJsonBody<{
        quantityDelta?: number;
        reorderThreshold?: number | null;
        reason?: string;
      }>(c);
      if (bodyResult.isFailure) {
        return resultProblemResponse(c, bodyResult);
      }

      const b = bodyResult.value;
      const result = await deps.adjustStockHandler.handle({
        productId,
        quantityDelta:
          typeof b.quantityDelta === "number" ? b.quantityDelta : Number(b.quantityDelta),
        reorderThreshold:
          b.reorderThreshold === undefined || b.reorderThreshold === null
            ? null
            : Number(b.reorderThreshold),
        reason: b.reason ?? "",
      });

      if (result.isFailure) {
        return resultProblemResponse(c, result);
      }
      return c.body(null, 204);
    },
  );

  router.get("/api/inventory/movements", requirePermission("inventory:read"), async (c) => {
    const productId = c.req.query("productId") ?? null;
    const limitRaw = c.req.query("limit");
    const limit = limitRaw ? Number.parseInt(limitRaw, 10) : 50;

    const result = await deps.getStockMovementsHandler.handle({
      productId,
      limit: Number.isFinite(limit) ? limit : 50,
    });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });

  return router;
}
