import type { IIntegrationEvent } from "../../../common/event-bus/events.js";

export interface ShipmentDeliveredIntegrationEvent extends IIntegrationEvent {
  readonly eventTypeName: "ShipmentDeliveredIntegrationEvent";
  readonly shipmentId: string;
  readonly shipmentNumber: string;
  readonly orderId: string;
  readonly deliveredAtUtc: Date;
}

export function createShipmentDeliveredIntegrationEvent(params: Omit<ShipmentDeliveredIntegrationEvent, "eventTypeName">): ShipmentDeliveredIntegrationEvent {
  return { ...params, eventTypeName: "ShipmentDeliveredIntegrationEvent" };
}
