import { OrdersDb } from "../database/orders-db.js";
import { type Clock, type IIntegrationEventHandler, OrbitApplicationError } from "../../../common/application/index.js";
import { Result } from "../../../common/domain/index.js";
import type { ShipmentDispatchedIntegrationEvent } from "../../shipments/contracts/index.js";

export interface MarkOrderShippedCommand {
  readonly orderId: string;
  readonly carrier: string;
  readonly trackingCode: string;
}

export class MarkOrderShippedCommandHandler {
  public constructor(
    private readonly deps: {
  db: OrdersDb;
  clock: Clock;
},
  ) {}

  public async handle(command: MarkOrderShippedCommand): Promise<Result<void>> {
    return this.deps.db.runInTransaction(async ({ orders }) => {
      const order = await orders.getById(command.orderId);
      if (!order) {
        return Result.ok();
      }
      order.markShipped(command.carrier, command.trackingCode, this.deps.clock.utcNow());
      await orders.update(order);
      return Result.ok();
    });
  }
}

export function createOrdersShipmentDispatchedIntegrationEventHandler(
  handler: MarkOrderShippedCommandHandler,
): IIntegrationEventHandler<ShipmentDispatchedIntegrationEvent> {
  return {
    handlerTypeName: "ShipmentDispatchedIntegrationEventHandler",
    async handle(integrationEvent: ShipmentDispatchedIntegrationEvent): Promise<void> {
      const res = await handler.handle({
        orderId: integrationEvent.orderId,
        carrier: integrationEvent.carrier,
        trackingCode: integrationEvent.trackingCode,
      });
      if (res.isFailure) {
        throw new OrbitApplicationError("MarkOrderShippedCommand", res.error);
      }
    },
  };
}
