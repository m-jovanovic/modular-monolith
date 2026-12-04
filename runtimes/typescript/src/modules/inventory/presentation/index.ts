import { Hono } from "hono";
import type { CommandHandler, QueryHandler } from "../../../common/application/index.js";
import type { OrbitHttpEnv } from "../../../common/presentation/index.js";
import type {
  AdjustStockCommand,
  PurchaseOrderResponse,
  CreatePurchaseOrderCommand,
  ReceivePurchaseOrderCommand,
  CancelPurchaseOrderCommand,
  GetPurchaseOrdersQuery,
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
import { registerCreatePurchaseOrderEndpoint } from "./purchase-orders/create-purchase-order.js";
import { registerReceivePurchaseOrderEndpoint } from "./purchase-orders/receive-purchase-order.js";
import { registerCancelPurchaseOrderEndpoint } from "./purchase-orders/cancel-purchase-order.js";
import { registerGetPurchaseOrdersEndpoint } from "./purchase-orders/get-purchase-orders.js";

export interface InventoryEndpointsDeps {
  readonly createPurchaseOrderHandler: CommandHandler<CreatePurchaseOrderCommand, string>;
  readonly receivePurchaseOrderHandler: CommandHandler<ReceivePurchaseOrderCommand, void>;
  readonly cancelPurchaseOrderHandler: CommandHandler<CancelPurchaseOrderCommand, void>;
  readonly getPurchaseOrdersHandler: QueryHandler<GetPurchaseOrdersQuery, readonly PurchaseOrderResponse[]>;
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

  registerCreatePurchaseOrderEndpoint(router, deps.createPurchaseOrderHandler);
  registerReceivePurchaseOrderEndpoint(router, deps.receivePurchaseOrderHandler);
  registerCancelPurchaseOrderEndpoint(router, deps.cancelPurchaseOrderHandler);
  registerGetPurchaseOrdersEndpoint(router, deps.getPurchaseOrdersHandler);

  registerGetStockItemsEndpoint(router, deps);
  registerGetStockByProductEndpoint(router, deps);
  registerRestockItemEndpoint(router, deps);
  registerAdjustStockEndpoint(router, deps);
  registerGetStockMovementsEndpoint(router, deps);

  return router;
}
