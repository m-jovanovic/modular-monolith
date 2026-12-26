import type { IIntegrationEvent } from "../../../common/event-bus/events.js";

export interface ShipmentDispatchedIntegrationEvent extends IIntegrationEvent {
  readonly eventTypeName: "ShipmentDispatchedIntegrationEvent";
  readonly shipmentId: string;
  readonly shipmentNumber: string;
  readonly orderId: string;
  readonly carrier: string;
  readonly trackingCode: string;
}

export function createShipmentDispatchedIntegrationEvent(params: Omit<ShipmentDispatchedIntegrationEvent, "eventTypeName">): ShipmentDispatchedIntegrationEvent {
  return { ...params, eventTypeName: "ShipmentDispatchedIntegrationEvent" };
}
