package io.modularmonolith.modules.orders;

import io.modularmonolith.common.eventbus.EventBusSubscriptions;
import io.modularmonolith.common.inbox.Inbox;
import io.modularmonolith.modules.orders.features.ConfirmOrderCancellation.OrderCancellationAcceptedIntegrationEventHandler;
import io.modularmonolith.modules.orders.features.ConfirmOrderStock.OrderStockReservedIntegrationEventHandler;
import io.modularmonolith.modules.orders.features.MarkOrderDelivered.ShipmentDeliveredIntegrationEventHandler;
import io.modularmonolith.modules.orders.features.MarkOrderFulfilmentStarted.ShipmentFulfilmentStartedIntegrationEventHandler;
import io.modularmonolith.modules.orders.features.MarkOrderShipped.ShipmentDispatchedIntegrationEventHandler;
import io.modularmonolith.modules.orders.features.RejectOrderStock.OrderStockRejectedIntegrationEventHandler;
import io.modularmonolith.modules.orders.features.UpdateCustomerProfile.UserProfileUpdatedIntegrationEventHandler;
import io.modularmonolith.modules.orders.features.UpsertCustomer.UserRegisteredIntegrationEventHandler;

public final class OrdersInboxRegistrar {
    private OrdersInboxRegistrar() {
    }

    public static void registerAll(EventBusSubscriptions subscriptions, OrdersModule facade, Inbox inbox) {
        inbox.subscribe(subscriptions, "orders.user-registered",
                new UserRegisteredIntegrationEventHandler(facade::upsertCustomer));
        inbox.subscribe(subscriptions, "orders.user-profile-updated",
                new UserProfileUpdatedIntegrationEventHandler(facade::updateCustomerProfile));
        inbox.subscribe(subscriptions, "orders.order-stock-reserved",
                new OrderStockReservedIntegrationEventHandler(facade::confirmStock));
        inbox.subscribe(subscriptions, "orders.order-stock-rejected",
                new OrderStockRejectedIntegrationEventHandler(facade::rejectStock));
        inbox.subscribe(subscriptions, "orders.shipment-dispatched",
                new ShipmentDispatchedIntegrationEventHandler(facade::markShipped));
        inbox.subscribe(subscriptions, "orders.shipment-delivered",
                new ShipmentDeliveredIntegrationEventHandler(facade::markDelivered));
        inbox.subscribe(subscriptions, "orders.shipment-fulfilment-started",
                new ShipmentFulfilmentStartedIntegrationEventHandler(facade::markFulfilmentStarted));
        inbox.subscribe(subscriptions, "orders.order-cancellation-accepted",
                new OrderCancellationAcceptedIntegrationEventHandler(facade::confirmCancellation));
    }
}
