import {
  type CommandHandler,
  type IIntegrationEventHandler,
  OrbitApplicationError,
} from "../../../../../common/application/index.js";
import type { OrderPlacedIntegrationEvent } from "../../../../orders/integration-events/index.js";
import type { ReserveOrderStockCommand } from "./command.js";

export function createOrderPlacedIntegrationEventHandler(
  handler: CommandHandler<ReserveOrderStockCommand, void>,
): IIntegrationEventHandler<OrderPlacedIntegrationEvent> {
  return {
    handlerTypeName: "OrderPlacedIntegrationEventHandler",
    async handle(integrationEvent: OrderPlacedIntegrationEvent): Promise<void> {
      const res = await handler.handle({
        customerId: integrationEvent.customerId ?? null,
          orderId: integrationEvent.orderId,
        orderNumber: integrationEvent.orderNumber,
        recipientName: integrationEvent.customerName,
        shippingStreet: integrationEvent.shippingStreet,
        shippingCity: integrationEvent.shippingCity,
        shippingCountry: integrationEvent.shippingCountry,
        shippingPostalCode: integrationEvent.shippingPostalCode,
        lines: integrationEvent.items.map((i) => ({
          productId: i.productId,
          sku: i.sku,
          productName: i.productName,
          quantity: i.quantity,
        })),
      });
      if (res.isFailure) {
        throw new OrbitApplicationError("ReserveOrderStockCommand", res.error);
      }
    },
  };
}
