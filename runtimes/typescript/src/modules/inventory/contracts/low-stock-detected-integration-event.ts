import type { IIntegrationEvent } from "../../../common/event-bus/events.js";

export interface LowStockDetectedIntegrationEvent extends IIntegrationEvent {
  readonly eventTypeName: "LowStockDetectedIntegrationEvent";
  readonly productId: string;
  readonly sku: string;
  readonly productName: string;
  readonly availableQuantity: number;
  readonly reorderThreshold: number;
}

export function createLowStockDetectedIntegrationEvent(params: Omit<LowStockDetectedIntegrationEvent, "eventTypeName">): LowStockDetectedIntegrationEvent {
  return { ...params, eventTypeName: "LowStockDetectedIntegrationEvent" };
}
