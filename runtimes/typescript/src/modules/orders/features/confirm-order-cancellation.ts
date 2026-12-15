import { OrdersDb } from "../database/orders-db.js";
import { type Clock, AppError } from "../../../common/kernel.js";
import { type IIntegrationEventHandler } from "../../../common/event-bus/events.js";
import { Result } from "../../../common/domain/index.js";
import type { OrderCancellationAcceptedIntegrationEvent } from "../../shipments/contracts/index.js";

export interface ConfirmOrderCancellationCommand {
  readonly orderId: string;
}

/** Completes, under the order's row lock, a cancellation Shipments accepted. */
export class ConfirmOrderCancellationCommandHandler {
  public constructor(
    private readonly deps: {
      db: OrdersDb;
      clock: Clock;
    },
  ) {}

  public async handle(command: ConfirmOrderCancellationCommand): Promise<Result<void>> {
    return this.deps.db.runInTransaction(async (tx) => {
      const order = await tx.getOrder(command.orderId);
      if (!order) {
        return Result.ok();
      }
      order.confirmCancellation(this.deps.clock());
      await tx.updateOrder(order);
      return Result.ok();
    });
  }
}

export function createOrderCancellationAcceptedIntegrationEventHandler(
  handler: ConfirmOrderCancellationCommandHandler,
): IIntegrationEventHandler<OrderCancellationAcceptedIntegrationEvent> {
  return {
    handlerTypeName: "OrderCancellationAcceptedIntegrationEventHandler",
    async handle(integrationEvent: OrderCancellationAcceptedIntegrationEvent): Promise<void> {
      const res = await handler.handle({ orderId: integrationEvent.orderId });
      if (res.isFailure) {
        throw new AppError("ConfirmOrderCancellationCommand", res.error);
      }
    },
  };
}
