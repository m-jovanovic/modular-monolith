import type { IDomainEvent } from "../../../../common/domain/index.js";

/** Raised when Shipments accepts an order's cancellation because the warehouse has not started on it. */
export interface OrderCancellationAcceptedDomainEvent extends IDomainEvent {
  readonly eventType: "Shipments.OrderCancellationAcceptedDomainEvent";
  readonly orderId: string;
  readonly orderNumber: string;
}
