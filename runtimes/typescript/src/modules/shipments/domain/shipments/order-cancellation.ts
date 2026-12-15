import { Entity, newUuid } from "../../../../common/domain/index.js";
import type { OrderCancellationAcceptedDomainEvent } from "./order-cancellation-accepted-domain-event.js";
import type { Shipment } from "./shipment.js";

/**
 * Shipments' decision on an order's cancellation. Shipments is the single decision point: Orders hears about
 * picking asynchronously, so only Shipments can tell whether the warehouse has started on the order.
 */
export class OrderCancellation extends Entity {
  private constructor(public readonly orderId: string) {
    super();
  }

  /**
   * Accepts the cancellation when the order has no shipment yet or its shipment is still Pending (which is then
   * cancelled), and refuses it (null) once the warehouse has started picking.
   */
  public static decide(orderId: string, orderNumber: string, shipment: Shipment | null, utcNow: Date): OrderCancellation | null {
    if (shipment !== null && shipment.cancelBeforeFulfilment(utcNow).isFailure) {
      return null;
    }
    const cancellation = new OrderCancellation(orderId);
    cancellation.raise({
      id: newUuid(),
      eventType: "Shipments.OrderCancellationAcceptedDomainEvent",
      occurredOnUtc: utcNow,
      orderId,
      orderNumber,
    } satisfies OrderCancellationAcceptedDomainEvent);
    return cancellation;
  }
}
