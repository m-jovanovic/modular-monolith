package io.orbit.modules.orders.infrastructure.inbox;

import io.orbit.common.application.IIntegrationEvent;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.eventbus.TopicSubscriptionRegistry;
import io.orbit.common.infrastructure.IdempotentInboxHandler;
import io.orbit.common.infrastructure.OutboxSerializer;
import io.orbit.modules.inventory.integrationevents.OrderStockRejectedIntegrationEvent;
import io.orbit.modules.inventory.integrationevents.OrderStockReservedIntegrationEvent;
import io.orbit.modules.orders.application.OrdersApplicationFacade;
import io.orbit.modules.orders.application.customers.updatecustomerprofile.UserProfileUpdatedIntegrationEventHandler;
import io.orbit.modules.orders.application.customers.upsertcustomer.UserRegisteredIntegrationEventHandler;
import io.orbit.modules.orders.application.orders.confirmorderstock.OrderStockReservedIntegrationEventHandler;
import io.orbit.modules.orders.application.orders.markorderdelivered.ShipmentDeliveredIntegrationEventHandler;
import io.orbit.modules.orders.application.orders.markordershipped.ShipmentDispatchedIntegrationEventHandler;
import io.orbit.modules.orders.application.orders.rejectorderstock.OrderStockRejectedIntegrationEventHandler;
import io.orbit.modules.orders.infrastructure.database.OrdersSchemaMigration;
import io.orbit.modules.shipments.integrationevents.ShipmentDeliveredIntegrationEvent;
import io.orbit.modules.shipments.integrationevents.ShipmentDispatchedIntegrationEvent;
import io.orbit.modules.users.integrationevents.UserProfileUpdatedIntegrationEvent;
import io.orbit.modules.users.integrationevents.UserRegisteredIntegrationEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

public final class OrdersInboxRegistrar {
    private OrdersInboxRegistrar() {
    }

    public static void registerAll(
            TopicSubscriptionRegistry registry,
            OrdersApplicationFacade facade,
            JdbcTemplate jdbc,
            TransactionTemplate tx,
            OutboxSerializer serializer) {
        registerInbox(registry, "orders.user-registered",
                UserRegisteredIntegrationEvent.class,
                new UserRegisteredIntegrationEventHandler(facade::upsertCustomer),
                jdbc, tx, serializer);
        registerInbox(registry, "orders.user-profile-updated",
                UserProfileUpdatedIntegrationEvent.class,
                new UserProfileUpdatedIntegrationEventHandler(cmd ->
                        facade.updateCustomerName(cmd.customerId(), cmd.firstName(), cmd.lastName())),
                jdbc, tx, serializer);
        registerInbox(registry, "orders.order-stock-reserved",
                OrderStockReservedIntegrationEvent.class,
                new OrderStockReservedIntegrationEventHandler(cmd -> facade.confirmStock(cmd.orderId())),
                jdbc, tx, serializer);
        registerInbox(registry, "orders.order-stock-rejected",
                OrderStockRejectedIntegrationEvent.class,
                new OrderStockRejectedIntegrationEventHandler(cmd -> facade.rejectStock(cmd.orderId(), cmd.reason())),
                jdbc, tx, serializer);
        registerInbox(registry, "orders.shipment-dispatched",
                ShipmentDispatchedIntegrationEvent.class,
                new ShipmentDispatchedIntegrationEventHandler(cmd ->
                        facade.markShipped(cmd.orderId(), cmd.carrier(), cmd.trackingCode())),
                jdbc, tx, serializer);
        registerInbox(registry, "orders.shipment-delivered",
                ShipmentDeliveredIntegrationEvent.class,
                new ShipmentDeliveredIntegrationEventHandler(cmd -> facade.markDelivered(cmd.orderId())),
                jdbc, tx, serializer);
    }

    private static <E extends IIntegrationEvent> void registerInbox(
            TopicSubscriptionRegistry registry,
            String subscriptionName,
            Class<E> eventType,
            IIntegrationEventHandler<E> inner,
            JdbcTemplate jdbc,
            TransactionTemplate tx,
            OutboxSerializer serializer) {
        IdempotentInboxHandler<E> decorated = new IdempotentInboxHandler<>(
                subscriptionName, inner, jdbc, tx, serializer, OrdersSchemaMigration.MESSAGING_SQL);
        registry.subscribe(eventType, subscriptionName, inner.getClass().getSimpleName(), decorated);
    }
}
