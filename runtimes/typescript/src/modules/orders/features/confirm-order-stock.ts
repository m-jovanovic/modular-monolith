import { OrdersDb } from "../database/orders-db.js";
import { type Clock, type IIntegrationEventHandler, OrbitApplicationError } from "../../../common/application/index.js";
import { Result } from "../../../common/domain/index.js";
import type { OrderStockReservedIntegrationEvent } from "../../inventory/contracts/index.js";

export interface ConfirmOrderStockCommand {
  readonly orderId: string;
}

export class ConfirmOrderStockCommandHandler {
  public constructor(
    private readonly deps: {
  db: OrdersDb;
  clock: Clock;
},
  ) {}

  public async handle(command: ConfirmOrderStockCommand): Promise<Result<void>> {
    return this.deps.db.runInTransaction(async ({ orders }) => {
      const order = await orders.getById(command.orderId);
      if (!order) {
        return Result.ok();
      }
      order.confirmStock(this.deps.clock.utcNow());
      await orders.update(order);
      return Result.ok();
    });
  }
}

export function createOrdersOrderStockReservedIntegrationEventHandler(
  handler: ConfirmOrderStockCommandHandler,
): IIntegrationEventHandler<OrderStockReservedIntegrationEvent> {
  return {
    handlerTypeName: "OrderStockReservedIntegrationEventHandler",
    async handle(integrationEvent: OrderStockReservedIntegrationEvent): Promise<void> {
      const res = await handler.handle({ orderId: integrationEvent.orderId });
      if (res.isFailure) {
        throw new OrbitApplicationError("ConfirmOrderStockCommand", res.error);
      }
    },
  };
}
