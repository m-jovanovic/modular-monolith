import type { CommandHandler } from "../../../../common/application/index.js";
import type { TopicSubscriptionRegistry } from "../../../../common/event-bus/index.js";
import {
  type PgPool,
  createIdempotentIntegrationEventHandler,
} from "../../../../common/infrastructure/index.js";
import type {
  OrderStockRejectedIntegrationEvent,
  OrderStockReservedIntegrationEvent,
} from "../../../inventory/integration-events/index.js";
import type {
  ShipmentDeliveredIntegrationEvent,
  ShipmentDispatchedIntegrationEvent,
} from "../../../shipments/integration-events/index.js";
import type {
  UserProfileUpdatedIntegrationEvent,
  UserRegisteredIntegrationEvent,
} from "../../../users/integration-events/index.js";
import {
  type ConfirmOrderStockCommand,
  type MarkOrderDeliveredCommand,
  type MarkOrderShippedCommand,
  type RejectOrderStockCommand,
  type UpsertCustomerCommand,
  createOrdersOrderStockRejectedIntegrationEventHandler,
  createOrdersOrderStockReservedIntegrationEventHandler,
  createOrdersShipmentDeliveredIntegrationEventHandler,
  createOrdersShipmentDispatchedIntegrationEventHandler,
  createOrdersUserProfileUpdatedIntegrationEventHandler,
  createOrdersUserRegisteredIntegrationEventHandler,
} from "../../application/index.js";
import type { OrdersUnitOfWork } from "../../domain/index.js";

export function registerOrdersInboxSubscriptions(deps: {
  pool: PgPool;
  schemaName: string;
  subscriptionRegistry: TopicSubscriptionRegistry;
  unitOfWork: OrdersUnitOfWork;
  upsertCustomerHandler: CommandHandler<UpsertCustomerCommand, void>;
  confirmOrderStockHandler: CommandHandler<ConfirmOrderStockCommand, void>;
  rejectOrderStockHandler: CommandHandler<RejectOrderStockCommand, void>;
  markOrderShippedHandler: CommandHandler<MarkOrderShippedCommand, void>;
  markOrderDeliveredHandler: CommandHandler<MarkOrderDeliveredCommand, void>;
}): void {
  const userRegisteredInbox = createIdempotentIntegrationEventHandler<UserRegisteredIntegrationEvent>(
    {
      pool: deps.pool,
      schemaName: deps.schemaName,
      subscriptionName: "orders.user-registered",
      innerHandler: createOrdersUserRegisteredIntegrationEventHandler(deps.upsertCustomerHandler),
    },
  );
  deps.subscriptionRegistry.subscribe<UserRegisteredIntegrationEvent>({
    eventTypeName: "UserRegisteredIntegrationEvent",
    subscriptionName: "orders.user-registered",
    handlerTypeName: userRegisteredInbox.handlerTypeName,
    handlerFactory: () => userRegisteredInbox,
  });

  const userProfileUpdatedInbox =
    createIdempotentIntegrationEventHandler<UserProfileUpdatedIntegrationEvent>({
      pool: deps.pool,
      schemaName: deps.schemaName,
      subscriptionName: "orders.user-profile-updated",
      innerHandler: createOrdersUserProfileUpdatedIntegrationEventHandler(deps.unitOfWork),
    });
  deps.subscriptionRegistry.subscribe<UserProfileUpdatedIntegrationEvent>({
    eventTypeName: "UserProfileUpdatedIntegrationEvent",
    subscriptionName: "orders.user-profile-updated",
    handlerTypeName: userProfileUpdatedInbox.handlerTypeName,
    handlerFactory: () => userProfileUpdatedInbox,
  });

  const stockReservedInbox =
    createIdempotentIntegrationEventHandler<OrderStockReservedIntegrationEvent>({
      pool: deps.pool,
      schemaName: deps.schemaName,
      subscriptionName: "orders.order-stock-reserved",
      innerHandler: createOrdersOrderStockReservedIntegrationEventHandler(
        deps.confirmOrderStockHandler,
      ),
    });
  deps.subscriptionRegistry.subscribe<OrderStockReservedIntegrationEvent>({
    eventTypeName: "OrderStockReservedIntegrationEvent",
    subscriptionName: "orders.order-stock-reserved",
    handlerTypeName: stockReservedInbox.handlerTypeName,
    handlerFactory: () => stockReservedInbox,
  });

  const stockRejectedInbox =
    createIdempotentIntegrationEventHandler<OrderStockRejectedIntegrationEvent>({
      pool: deps.pool,
      schemaName: deps.schemaName,
      subscriptionName: "orders.order-stock-rejected",
      innerHandler: createOrdersOrderStockRejectedIntegrationEventHandler(
        deps.rejectOrderStockHandler,
      ),
    });
  deps.subscriptionRegistry.subscribe<OrderStockRejectedIntegrationEvent>({
    eventTypeName: "OrderStockRejectedIntegrationEvent",
    subscriptionName: "orders.order-stock-rejected",
    handlerTypeName: stockRejectedInbox.handlerTypeName,
    handlerFactory: () => stockRejectedInbox,
  });

  const shipmentDispatchedInbox =
    createIdempotentIntegrationEventHandler<ShipmentDispatchedIntegrationEvent>({
      pool: deps.pool,
      schemaName: deps.schemaName,
      subscriptionName: "orders.shipment-dispatched",
      innerHandler: createOrdersShipmentDispatchedIntegrationEventHandler(
        deps.markOrderShippedHandler,
      ),
    });
  deps.subscriptionRegistry.subscribe<ShipmentDispatchedIntegrationEvent>({
    eventTypeName: "ShipmentDispatchedIntegrationEvent",
    subscriptionName: "orders.shipment-dispatched",
    handlerTypeName: shipmentDispatchedInbox.handlerTypeName,
    handlerFactory: () => shipmentDispatchedInbox,
  });

  const shipmentDeliveredInbox =
    createIdempotentIntegrationEventHandler<ShipmentDeliveredIntegrationEvent>({
      pool: deps.pool,
      schemaName: deps.schemaName,
      subscriptionName: "orders.shipment-delivered",
      innerHandler: createOrdersShipmentDeliveredIntegrationEventHandler(
        deps.markOrderDeliveredHandler,
      ),
    });
  deps.subscriptionRegistry.subscribe<ShipmentDeliveredIntegrationEvent>({
    eventTypeName: "ShipmentDeliveredIntegrationEvent",
    subscriptionName: "orders.shipment-delivered",
    handlerTypeName: shipmentDeliveredInbox.handlerTypeName,
    handlerFactory: () => shipmentDeliveredInbox,
  });
}
