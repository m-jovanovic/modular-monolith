import { Hono } from "hono";
import type { CommandHandler, QueryHandler } from "../../../common/application/index.js";
import type { OrbitHttpEnv } from "../../../common/presentation/index.js";
import type {
  ConfirmShipmentDeliveryCommand,
  DispatchShipmentCommand,
  GetShipmentByIdQuery,
  GetShipmentsQuery,
  MarkShipmentPackedCommand,
  ShipmentResponse,
  StartShipmentPickingCommand,
} from "../application/index.js";
import {
  registerConfirmShipmentDeliveryEndpoint,
  registerDispatchShipmentEndpoint,
  registerGetShipmentByIdEndpoint,
  registerGetShipmentsEndpoint,
  registerMarkShipmentPackedEndpoint,
  registerStartShipmentPickingEndpoint,
} from "./shipments/index.js";

export * from "./permissions.js";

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

  registerGetShipmentsEndpoint(router, deps);
  registerGetShipmentByIdEndpoint(router, deps);
  registerStartShipmentPickingEndpoint(router, deps);
  registerMarkShipmentPackedEndpoint(router, deps);
  registerDispatchShipmentEndpoint(router, deps);
  registerConfirmShipmentDeliveryEndpoint(router, deps);

  return router;
}
