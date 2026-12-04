import { Hono } from "hono";
import type { CommandHandler, QueryHandler } from "../../../common/application/index.js";
import type { OrbitHttpEnv } from "../../../common/presentation/index.js";
import type {
  AdjustStockCommand,
  GetStockByProductQuery,
  GetStockItemsQuery,
  GetStockMovementsQuery,
  RestockItemCommand,
  StockItemResponse,
  StockMovementResponse,
} from "../application/index.js";
import { registerGetStockMovementsEndpoint } from "./movements/index.js";
import {
  registerAdjustStockEndpoint,
  registerGetStockByProductEndpoint,
  registerGetStockItemsEndpoint,
  registerRestockItemEndpoint,
} from "./stock/index.js";

export * from "./permissions.js";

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

  registerGetStockItemsEndpoint(router, deps);
  registerGetStockByProductEndpoint(router, deps);
  registerRestockItemEndpoint(router, deps);
  registerAdjustStockEndpoint(router, deps);
  registerGetStockMovementsEndpoint(router, deps);

  return router;
}
