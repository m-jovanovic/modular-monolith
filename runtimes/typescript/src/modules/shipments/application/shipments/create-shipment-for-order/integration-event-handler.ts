import {
  type CommandHandler,
  type IIntegrationEventHandler,
  OrbitApplicationError,
} from "../../../../../common/application/index.js";
import type { OrderStockReservedIntegrationEvent } from "../../../../inventory/integration-events/index.js";
import type { CreateShipmentForOrderCommand } from "./command.js";

export function createShipmentsOrderStockReservedIntegrationEventHandler(
  handler: CommandHandler<CreateShipmentForOrderCommand, string>,
): IIntegrationEventHandler<OrderStockReservedIntegrationEvent> {
  return {
    handlerTypeName: "OrderStockReservedIntegrationEventHandler",
    async handle(integrationEvent: OrderStockReservedIntegrationEvent): Promise<void> {
      const res = await handler.handle({
        customerId: integrationEvent.customerId ?? null,
          orderId: integrationEvent.orderId,
        orderNumber: integrationEvent.orderNumber,
        recipientName: integrationEvent.recipientName,
        shippingStreet: integrationEvent.shippingStreet,
        shippingCity: integrationEvent.shippingCity,
        shippingCountry: integrationEvent.shippingCountry,
        shippingPostalCode: integrationEvent.shippingPostalCode,
        items: integrationEvent.reservedItems.map((i) => ({
          productId: i.productId,
          sku: i.sku,
          productName: i.productName,
          quantity: i.quantity,
        })),
      });
      if (res.isFailure) {
        throw new OrbitApplicationError("CreateShipmentForOrderCommand", res.error);
      }
    },
  };
}
