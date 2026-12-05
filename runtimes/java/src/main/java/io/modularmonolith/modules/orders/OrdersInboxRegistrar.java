package io.modularmonolith.modules.orders;

import io.modularmonolith.common.application.IIntegrationEvent;
import io.modularmonolith.common.application.IIntegrationEventHandler;
import io.modularmonolith.common.eventbus.TopicSubscriptionRegistry;
import io.modularmonolith.common.infrastructure.IdempotentInboxHandler;
import io.modularmonolith.common.infrastructure.OutboxSerializer;
import io.modularmonolith.modules.inventory.contracts.OrderStockRejectedIntegrationEvent;
import io.modularmonolith.modules.inventory.contracts.OrderStockReservedIntegrationEvent;
import io.modularmonolith.modules.orders.database.OrdersSchemaMigration;
import io.modularmonolith.modules.orders.features.ConfirmOrderStock.OrderStockReservedIntegrationEventHandler;
import io.modularmonolith.modules.orders.features.MarkOrderDelivered.ShipmentDeliveredIntegrationEventHandler;
import io.modularmonolith.modules.orders.features.MarkOrderShipped.ShipmentDispatchedIntegrationEventHandler;
import io.modularmonolith.modules.orders.features.RejectOrderStock.OrderStockRejectedIntegrationEventHandler;
import io.modularmonolith.modules.orders.features.UpdateCustomerProfile.UserProfileUpdatedIntegrationEventHandler;
import io.modularmonolith.modules.orders.features.UpsertCustomer.UserRegisteredIntegrationEventHandler;
import io.modularmonolith.modules.shipments.contracts.ShipmentDeliveredIntegrationEvent;
import io.modularmonolith.modules.shipments.contracts.ShipmentDispatchedIntegrationEvent;
import io.modularmonolith.modules.users.contracts.UserProfileUpdatedIntegrationEvent;
import io.modularmonolith.modules.users.contracts.UserRegisteredIntegrationEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

public final class OrdersInboxRegistrar {
    private OrdersInboxRegistrar() {
    }

    public static void registerAll(
            TopicSubscriptionRegistry registry,
            OrdersModule facade,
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
