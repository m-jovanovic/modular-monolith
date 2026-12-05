package io.orbit.modules.inventory;

import io.orbit.common.application.IIntegrationEvent;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.eventbus.TopicSubscriptionRegistry;
import io.orbit.common.infrastructure.IdempotentInboxHandler;
import io.orbit.common.infrastructure.OutboxSerializer;
import io.orbit.modules.catalog.contracts.ProductDiscontinuedIntegrationEvent;
import io.orbit.modules.catalog.contracts.ProductPublishedIntegrationEvent;
import io.orbit.modules.inventory.database.InventorySchemaMigration;
import io.orbit.modules.inventory.features.CommitDispatchedStock.ShipmentDispatchedIntegrationEventHandler;
import io.orbit.modules.inventory.features.MarkStockDiscontinued.ProductDiscontinuedIntegrationEventHandler;
import io.orbit.modules.inventory.features.ProvisionStockItem.ProductPublishedIntegrationEventHandler;
import io.orbit.modules.inventory.features.ReleaseOrderStock.OrderCancelledIntegrationEventHandler;
import io.orbit.modules.inventory.features.ReserveOrderStock.OrderPlacedIntegrationEventHandler;
import io.orbit.modules.orders.contracts.OrderCancelledIntegrationEvent;
import io.orbit.modules.orders.contracts.OrderPlacedIntegrationEvent;
import io.orbit.modules.shipments.contracts.ShipmentDispatchedIntegrationEvent;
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
