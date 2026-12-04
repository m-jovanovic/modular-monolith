import type { CommandHandler } from "../../../../common/application/index.js";
import type { TopicSubscriptionRegistry } from "../../../../common/event-bus/index.js";
import {
  type PgPool,
  createIdempotentIntegrationEventHandler,
} from "../../../../common/infrastructure/index.js";
import type { OrderStockReservedIntegrationEvent } from "../../../inventory/integration-events/index.js";
import type { OrderCancelledIntegrationEvent } from "../../../orders/integration-events/index.js";
import {
  type CancelShipmentByOrderCommand,
  type CreateShipmentForOrderCommand,
  createShipmentsOrderCancelledIntegrationEventHandler,
  createShipmentsOrderStockReservedIntegrationEventHandler,
} from "../../application/index.js";

export function registerShipmentsInboxSubscriptions(deps: {
  pool: PgPool;
  schemaName: string;
  subscriptionRegistry: TopicSubscriptionRegistry;
  createShipmentForOrderHandler: CommandHandler<CreateShipmentForOrderCommand, string>;
  cancelShipmentByOrderHandler: CommandHandler<CancelShipmentByOrderCommand, void>;
}): void {
  const stockReservedInbox =
    createIdempotentIntegrationEventHandler<OrderStockReservedIntegrationEvent>({
      pool: deps.pool,
      schemaName: deps.schemaName,
      subscriptionName: "shipments.order-stock-reserved",
      innerHandler: createShipmentsOrderStockReservedIntegrationEventHandler(
        deps.createShipmentForOrderHandler,
      ),
    });
  deps.subscriptionRegistry.subscribe<OrderStockReservedIntegrationEvent>({
    eventTypeName: "OrderStockReservedIntegrationEvent",
    subscriptionName: "shipments.order-stock-reserved",
    handlerTypeName: stockReservedInbox.handlerTypeName,
    handlerFactory: () => stockReservedInbox,
  });

  const orderCancelledInbox =
    createIdempotentIntegrationEventHandler<OrderCancelledIntegrationEvent>({
      pool: deps.pool,
      schemaName: deps.schemaName,
      subscriptionName: "shipments.order-cancelled",
      innerHandler: createShipmentsOrderCancelledIntegrationEventHandler(
        deps.cancelShipmentByOrderHandler,
      ),
    });
  deps.subscriptionRegistry.subscribe<OrderCancelledIntegrationEvent>({
    eventTypeName: "OrderCancelledIntegrationEvent",
    subscriptionName: "shipments.order-cancelled",
    handlerTypeName: orderCancelledInbox.handlerTypeName,
    handlerFactory: () => orderCancelledInbox,
  });
}
