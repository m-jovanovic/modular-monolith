package io.modularmonolith.modules.shipments;

import io.modularmonolith.common.application.IIntegrationEvent;
import io.modularmonolith.common.application.IIntegrationEventHandler;
import io.modularmonolith.common.eventbus.TopicSubscriptionRegistry;
import io.modularmonolith.common.infrastructure.IdempotentInboxHandler;
import io.modularmonolith.common.infrastructure.OutboxSerializer;
import io.modularmonolith.modules.inventory.contracts.OrderStockReservedIntegrationEvent;
import io.modularmonolith.modules.orders.contracts.OrderCancelledIntegrationEvent;
import io.modularmonolith.modules.shipments.database.ShipmentsSchemaMigration;
import io.modularmonolith.modules.shipments.features.CancelShipmentByOrder.OrderCancelledIntegrationEventHandler;
import io.modularmonolith.modules.shipments.features.CreateShipmentForOrder.OrderStockReservedIntegrationEventHandler;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

public final class ShipmentsInboxRegistrar {
    private ShipmentsInboxRegistrar() {
    }

    public static void registerAll(
            TopicSubscriptionRegistry registry,
            ShipmentsModule facade,
            JdbcTemplate jdbc,
            TransactionTemplate tx,
            OutboxSerializer serializer) {
        registerInbox(registry, "shipments.order-stock-reserved",
                OrderStockReservedIntegrationEvent.class,
                new OrderStockReservedIntegrationEventHandler(facade::createShipmentForOrder),
                jdbc, tx, serializer);
        registerInbox(registry, "shipments.order-cancelled",
                OrderCancelledIntegrationEvent.class,
                new OrderCancelledIntegrationEventHandler(cmd -> facade.cancelByOrder(cmd.orderId())),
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
                subscriptionName, inner, jdbc, tx, serializer, ShipmentsSchemaMigration.MESSAGING_SQL);
        registry.subscribe(eventType, subscriptionName, inner.getClass().getSimpleName(), decorated);
    }
}
