import { ShipmentsDb } from "../database/shipments-db.js";
import { type Clock, type DomainEventHandler, AppError } from "../../../common/kernel.js";
import { type IEventBus, type IIntegrationEventHandler } from "../../../common/event-bus/events.js";
import { Result } from "../../../common/domain/index.js";
import { OrderCancellation, type OrderCancellationAcceptedDomainEvent } from "../domain/index.js";
import { createOrderCancellationAcceptedIntegrationEvent } from "../contracts/index.js";
import type { OrderCancelledIntegrationEvent } from "../../orders/contracts/index.js";

export interface CancelShipmentByOrderCommand {
  readonly orderId: string;
  readonly orderNumber: string;
}

/**
 * Decides an order's cancellation under the order's lock: accepted while the warehouse has not started on the
 * order (a Pending shipment is cancelled, and OrderCancellationAccepted tells Orders and Inventory), refused once
 * picking started (nothing changes: Orders learns from shipment-fulfilment-started that the order goes on).
 */
export class CancelShipmentByOrderCommandHandler {
  public constructor(
    private readonly deps: {
      db: ShipmentsDb;
      clock: Clock;
    },
  ) {}

  public async handle(command: CancelShipmentByOrderCommand): Promise<Result<void>> {
    return this.deps.db.runInTransaction(async (tx) => {
      await tx.lockOrder(command.orderId);
      if (await tx.isOrderCancelled(command.orderId)) {
        return Result.ok();
      }
      const shipment = await tx.getShipmentByOrderId(command.orderId);
      const cancellation = OrderCancellation.decide(command.orderId, command.orderNumber, shipment, this.deps.clock());
      if (cancellation === null) {
        return Result.ok();
      }
      if (shipment !== null) {
        await tx.updateShipment(shipment);
      }
      await tx.recordAcceptedCancellation(cancellation);
      return Result.ok();
    });
  }
}

export function createShipmentsOrderCancelledIntegrationEventHandler(
  handler: CancelShipmentByOrderCommandHandler,
): IIntegrationEventHandler<OrderCancelledIntegrationEvent> {
  return {
    handlerTypeName: "OrderCancelledIntegrationEventHandler",
    async handle(integrationEvent: OrderCancelledIntegrationEvent): Promise<void> {
      const res = await handler.handle({ orderId: integrationEvent.orderId, orderNumber: integrationEvent.orderNumber });
      if (res.isFailure) {
        throw new AppError("CancelShipmentByOrderCommand", res.error);
      }
    },
  };
}

export function createOrderCancellationAcceptedDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<OrderCancellationAcceptedDomainEvent> {
  return {
    handlerName: "Shipments.OrderCancellationAcceptedDomainEventHandler",
    eventType: "Shipments.OrderCancellationAcceptedDomainEvent",
    async handle(domainEvent: OrderCancellationAcceptedDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createOrderCancellationAcceptedIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          orderId: domainEvent.orderId,
          orderNumber: domainEvent.orderNumber,
        }),
      );
    },
  };
}
