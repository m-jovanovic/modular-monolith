import { OrdersDb } from "../database/orders-db.js";
import { type Clock, type IIntegrationEventHandler, OrbitApplicationError } from "../../../common/application/index.js";
import { Result } from "../../../common/domain/index.js";
import type { OrderStockRejectedIntegrationEvent } from "../../inventory/contracts/index.js";

export interface RejectOrderStockCommand {
  readonly orderId: string;
  readonly reason: string;
}

export class RejectOrderStockCommandHandler {
  public constructor(
    private readonly deps: {
  db: OrdersDb;
  clock: Clock;
},
  ) {}

  public async handle(command: RejectOrderStockCommand): Promise<Result<void>> {
    return this.deps.db.runInTransaction(async ({ orders }) => {
      const order = await orders.getById(command.orderId);
      if (!order) {
        return Result.ok();
      }
      order.rejectNoStock(command.reason, this.deps.clock.utcNow());
      await orders.update(order);
      return Result.ok();
    });
  }
}

export function createOrdersOrderStockRejectedIntegrationEventHandler(
  handler: RejectOrderStockCommandHandler,
): IIntegrationEventHandler<OrderStockRejectedIntegrationEvent> {
  return {
    handlerTypeName: "OrderStockRejectedIntegrationEventHandler",
    async handle(integrationEvent: OrderStockRejectedIntegrationEvent): Promise<void> {
      const res = await handler.handle({
        orderId: integrationEvent.orderId,
        reason: integrationEvent.reason,
      });
      if (res.isFailure) {
        throw new OrbitApplicationError("RejectOrderStockCommand", res.error);
      }
    },
  };
}
