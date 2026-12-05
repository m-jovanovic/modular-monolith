package io.modularmonolith.modules.inventory;

import io.modularmonolith.common.application.IIntegrationEvent;
import io.modularmonolith.common.application.IIntegrationEventHandler;
import io.modularmonolith.common.eventbus.TopicSubscriptionRegistry;
import io.modularmonolith.common.infrastructure.IdempotentInboxHandler;
import io.modularmonolith.common.infrastructure.OutboxSerializer;
import io.modularmonolith.modules.catalog.contracts.ProductDiscontinuedIntegrationEvent;
import io.modularmonolith.modules.catalog.contracts.ProductPublishedIntegrationEvent;
import io.modularmonolith.modules.inventory.database.InventorySchemaMigration;
import io.modularmonolith.modules.inventory.features.CommitDispatchedStock.ShipmentDispatchedIntegrationEventHandler;
import io.modularmonolith.modules.inventory.features.MarkStockDiscontinued.ProductDiscontinuedIntegrationEventHandler;
import io.modularmonolith.modules.inventory.features.ProvisionStockItem.ProductPublishedIntegrationEventHandler;
import io.modularmonolith.modules.inventory.features.ReleaseOrderStock.OrderCancelledIntegrationEventHandler;
import io.modularmonolith.modules.inventory.features.ReserveOrderStock.OrderPlacedIntegrationEventHandler;
import io.modularmonolith.modules.orders.contracts.OrderCancelledIntegrationEvent;
import io.modularmonolith.modules.orders.contracts.OrderPlacedIntegrationEvent;
import io.modularmonolith.modules.shipments.contracts.ShipmentDispatchedIntegrationEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

public final class InventoryInboxRegistrar {
    private InventoryInboxRegistrar() {
    }

    public static void registerAll(
            TopicSubscriptionRegistry registry,
            InventoryModule facade,
            JdbcTemplate jdbc,
            TransactionTemplate tx,
            OutboxSerializer serializer) {
        registerInbox(registry, "inventory.product-published",
                ProductPublishedIntegrationEvent.class,
                new ProductPublishedIntegrationEventHandler(facade::provisionStockItem),
                jdbc, tx, serializer);
        registerInbox(registry, "inventory.product-discontinued",
                ProductDiscontinuedIntegrationEvent.class,
                new ProductDiscontinuedIntegrationEventHandler(facade::markDiscontinued),
                jdbc, tx, serializer);
        registerInbox(registry, "inventory.order-placed",
                OrderPlacedIntegrationEvent.class,
                new OrderPlacedIntegrationEventHandler(facade::reserveOrderStock),
                jdbc, tx, serializer);
        registerInbox(registry, "inventory.order-cancelled",
                OrderCancelledIntegrationEvent.class,
                new OrderCancelledIntegrationEventHandler(facade::releaseOrderStock),
                jdbc, tx, serializer);
        registerInbox(registry, "inventory.shipment-dispatched",
                ShipmentDispatchedIntegrationEvent.class,
                new ShipmentDispatchedIntegrationEventHandler(facade::commitDispatchedStock),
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
                subscriptionName, inner, jdbc, tx, serializer, InventorySchemaMigration.MESSAGING_SQL);
        registry.subscribe(eventType, subscriptionName, inner.getClass().getSimpleName(), decorated);
    }
}
