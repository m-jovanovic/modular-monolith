package io.orbit.modules.inventory.infrastructure.inbox;

import io.orbit.common.application.IIntegrationEvent;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.eventbus.TopicSubscriptionRegistry;
import io.orbit.common.infrastructure.IdempotentInboxHandler;
import io.orbit.common.infrastructure.OutboxSerializer;
import io.orbit.modules.catalog.integrationevents.ProductDiscontinuedIntegrationEvent;
import io.orbit.modules.catalog.integrationevents.ProductPublishedIntegrationEvent;
import io.orbit.modules.inventory.application.InventoryApplicationFacade;
import io.orbit.modules.inventory.application.reservations.commitdispatchedstock.ShipmentDispatchedIntegrationEventHandler;
import io.orbit.modules.inventory.application.reservations.releaseorderstock.OrderCancelledIntegrationEventHandler;
import io.orbit.modules.inventory.application.reservations.reserveorderstock.OrderPlacedIntegrationEventHandler;
import io.orbit.modules.inventory.application.stock.markstockdiscontinued.ProductDiscontinuedIntegrationEventHandler;
import io.orbit.modules.inventory.application.stock.provisionstockitem.ProductPublishedIntegrationEventHandler;
import io.orbit.modules.inventory.infrastructure.database.InventorySchemaMigration;
import io.orbit.modules.orders.integrationevents.OrderCancelledIntegrationEvent;
import io.orbit.modules.orders.integrationevents.OrderPlacedIntegrationEvent;
import io.orbit.modules.shipments.integrationevents.ShipmentDispatchedIntegrationEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

public final class InventoryInboxRegistrar {
    private InventoryInboxRegistrar() {
    }

    public static void registerAll(
            TopicSubscriptionRegistry registry,
            InventoryApplicationFacade facade,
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
