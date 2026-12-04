import type { CommandHandler } from "../../../../common/application/index.js";
import type { TopicSubscriptionRegistry } from "../../../../common/event-bus/index.js";
import {
  type PgPool,
  createIdempotentIntegrationEventHandler,
} from "../../../../common/infrastructure/index.js";
import type {
  ProductDiscontinuedIntegrationEvent,
  ProductPublishedIntegrationEvent,
} from "../../../catalog/integration-events/index.js";
import type {
  OrderCancelledIntegrationEvent,
  OrderPlacedIntegrationEvent,
} from "../../../orders/integration-events/index.js";
import type { ShipmentDispatchedIntegrationEvent } from "../../../shipments/integration-events/index.js";
import {
  type CommitDispatchedStockCommand,
  type MarkStockDiscontinuedCommand,
  type ProvisionStockItemCommand,
  type ReleaseOrderStockCommand,
  type ReserveOrderStockCommand,
  createInventoryOrderCancelledIntegrationEventHandler,
  createInventoryShipmentDispatchedIntegrationEventHandler,
  createOrderPlacedIntegrationEventHandler,
  createProductDiscontinuedIntegrationEventHandler,
  createProductPublishedIntegrationEventHandler,
} from "../../application/index.js";

export function registerInventoryInboxSubscriptions(deps: {
  pool: PgPool;
  schemaName: string;
  subscriptionRegistry: TopicSubscriptionRegistry;
  provisionStockItemHandler: CommandHandler<ProvisionStockItemCommand, void>;
  markStockDiscontinuedHandler: CommandHandler<MarkStockDiscontinuedCommand, void>;
  reserveOrderStockHandler: CommandHandler<ReserveOrderStockCommand, void>;
  releaseOrderStockHandler: CommandHandler<ReleaseOrderStockCommand, void>;
  commitDispatchedStockHandler: CommandHandler<CommitDispatchedStockCommand, void>;
}): void {
  const productPublishedInbox =
    createIdempotentIntegrationEventHandler<ProductPublishedIntegrationEvent>({
      pool: deps.pool,
      schemaName: deps.schemaName,
      subscriptionName: "inventory.product-published",
      innerHandler: createProductPublishedIntegrationEventHandler(deps.provisionStockItemHandler),
    });
  deps.subscriptionRegistry.subscribe<ProductPublishedIntegrationEvent>({
    eventTypeName: "ProductPublishedIntegrationEvent",
    subscriptionName: "inventory.product-published",
    handlerTypeName: productPublishedInbox.handlerTypeName,
    handlerFactory: () => productPublishedInbox,
  });

  const productDiscontinuedInbox =
    createIdempotentIntegrationEventHandler<ProductDiscontinuedIntegrationEvent>({
      pool: deps.pool,
      schemaName: deps.schemaName,
      subscriptionName: "inventory.product-discontinued",
      innerHandler: createProductDiscontinuedIntegrationEventHandler(
        deps.markStockDiscontinuedHandler,
      ),
    });
  deps.subscriptionRegistry.subscribe<ProductDiscontinuedIntegrationEvent>({
    eventTypeName: "ProductDiscontinuedIntegrationEvent",
    subscriptionName: "inventory.product-discontinued",
    handlerTypeName: productDiscontinuedInbox.handlerTypeName,
    handlerFactory: () => productDiscontinuedInbox,
  });

  const orderPlacedInbox = createIdempotentIntegrationEventHandler<OrderPlacedIntegrationEvent>({
    pool: deps.pool,
    schemaName: deps.schemaName,
    subscriptionName: "inventory.order-placed",
    innerHandler: createOrderPlacedIntegrationEventHandler(deps.reserveOrderStockHandler),
  });
  deps.subscriptionRegistry.subscribe<OrderPlacedIntegrationEvent>({
    eventTypeName: "OrderPlacedIntegrationEvent",
    subscriptionName: "inventory.order-placed",
    handlerTypeName: orderPlacedInbox.handlerTypeName,
    handlerFactory: () => orderPlacedInbox,
  });

  const orderCancelledInbox =
    createIdempotentIntegrationEventHandler<OrderCancelledIntegrationEvent>({
      pool: deps.pool,
      schemaName: deps.schemaName,
      subscriptionName: "inventory.order-cancelled",
      innerHandler: createInventoryOrderCancelledIntegrationEventHandler(
        deps.releaseOrderStockHandler,
      ),
    });
  deps.subscriptionRegistry.subscribe<OrderCancelledIntegrationEvent>({
    eventTypeName: "OrderCancelledIntegrationEvent",
    subscriptionName: "inventory.order-cancelled",
    handlerTypeName: orderCancelledInbox.handlerTypeName,
    handlerFactory: () => orderCancelledInbox,
  });

  const shipmentDispatchedInbox =
    createIdempotentIntegrationEventHandler<ShipmentDispatchedIntegrationEvent>({
      pool: deps.pool,
      schemaName: deps.schemaName,
      subscriptionName: "inventory.shipment-dispatched",
      innerHandler: createInventoryShipmentDispatchedIntegrationEventHandler(
        deps.commitDispatchedStockHandler,
      ),
    });
  deps.subscriptionRegistry.subscribe<ShipmentDispatchedIntegrationEvent>({
    eventTypeName: "ShipmentDispatchedIntegrationEvent",
    subscriptionName: "inventory.shipment-dispatched",
    handlerTypeName: shipmentDispatchedInbox.handlerTypeName,
    handlerFactory: () => shipmentDispatchedInbox,
  });
}
