import { Hono } from "hono";
import type { CommandHandler, PagedList, QueryHandler } from "../../../common/application/index.js";
import type { OrbitHttpEnv } from "../../../common/presentation/index.js";
import type {
  CancelOrderCommand,
  GetOrderByIdQuery,
  GetOrdersOverviewQuery,
  GetOrdersQuery,
  OrderResponse,
  OrdersOverviewResponse,
  PlaceOrderCommand,
} from "../application/index.js";
import {
  registerCancelOrderEndpoint,
  registerGetOrderByIdEndpoint,
  registerGetOrdersEndpoint,
  registerGetOrdersOverviewEndpoint,
  registerPlaceOrderEndpoint,
} from "./orders/index.js";

export * from "./permissions.js";

export interface OrdersEndpointsDeps {
  readonly placeOrderHandler: CommandHandler<PlaceOrderCommand, string>;
  readonly getOrdersHandler: QueryHandler<GetOrdersQuery, PagedList<OrderResponse>>;
  readonly getOrderByIdHandler: QueryHandler<GetOrderByIdQuery, OrderResponse>;
  readonly getOrdersOverviewHandler: QueryHandler<GetOrdersOverviewQuery, OrdersOverviewResponse>;
  readonly cancelOrderHandler: CommandHandler<CancelOrderCommand, void>;
}

export function createOrdersRouter(deps: OrdersEndpointsDeps): Hono<OrbitHttpEnv> {
  const router = new Hono<OrbitHttpEnv>();

  registerPlaceOrderEndpoint(router, deps);
  registerGetOrdersEndpoint(router, deps);
  registerGetOrdersOverviewEndpoint(router, deps);
  registerGetOrderByIdEndpoint(router, deps);
  registerCancelOrderEndpoint(router, deps);

  return router;
}
