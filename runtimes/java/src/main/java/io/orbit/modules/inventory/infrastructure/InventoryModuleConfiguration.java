package io.orbit.modules.inventory.infrastructure;

import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.IEventBus;
import io.orbit.common.application.IIntegrationEvent;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.eventbus.TopicSubscriptionRegistry;
import io.orbit.common.infrastructure.IdempotentInboxHandler;
import io.orbit.common.infrastructure.ModuleOutboxSupport;
import io.orbit.common.infrastructure.ModuleOutboxWorker;
import io.orbit.common.infrastructure.ModuleSchemaMigration;
import io.orbit.common.infrastructure.OutboxActivityTracker;
import io.orbit.common.infrastructure.OutboxSerializer;
import io.orbit.common.infrastructure.OutboxWakeupSignal;
import io.orbit.common.infrastructure.RegisteredModuleSchema;
import io.orbit.modules.catalog.integrationevents.ProductDiscontinuedIntegrationEvent;
import io.orbit.modules.catalog.integrationevents.ProductPublishedIntegrationEvent;
import io.orbit.modules.inventory.application.InventoryApplicationFacade;
import io.orbit.modules.inventory.application.InventoryEventHandlers;
import io.orbit.modules.inventory.domain.InventoryDomainTypes.IInventoryUnitOfWork;
import io.orbit.modules.inventory.domain.InventoryDomainTypes.LowStockDetectedDomainEvent;
import io.orbit.modules.inventory.domain.InventoryDomainTypes.OrderStockRejectedDomainEvent;
import io.orbit.modules.inventory.domain.InventoryDomainTypes.OrderStockReservedDomainEvent;
import io.orbit.modules.orders.integrationevents.OrderCancelledIntegrationEvent;
import io.orbit.modules.orders.integrationevents.OrderPlacedIntegrationEvent;
import io.orbit.modules.shipments.integrationevents.ShipmentDispatchedIntegrationEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration
public class InventoryModuleConfiguration {

    @Bean
    public RegisteredModuleSchema inventoryModuleSchema() {
        return new RegisteredModuleSchema("Inventory", "inventory", "InventoryDbContext");
    }

    @Bean
    public ModuleSchemaMigration inventorySchemaMigration(JdbcTemplate jdbcTemplate) {
        return new InventorySchemaMigration(jdbcTemplate);
    }

    @Bean
    public OutboxWakeupSignal inventoryOutboxSignal() {
        return new OutboxWakeupSignal();
    }

    @Bean
    public InventoryApplicationFacade inventoryApplicationFacade(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            OutboxSerializer outboxSerializer,
            OutboxWakeupSignal inventoryOutboxSignal,
            IDateTimeProvider dateTimeProvider,
            TopicSubscriptionRegistry subscriptionRegistry) {
        outboxSerializer.registerDomainEvent(OrderStockReservedDomainEvent.class);
        outboxSerializer.registerDomainEvent(OrderStockRejectedDomainEvent.class);
        outboxSerializer.registerDomainEvent(LowStockDetectedDomainEvent.class);

        ModuleOutboxSupport outbox = new ModuleOutboxSupport(
                jdbcTemplate, outboxSerializer, inventoryOutboxSignal, InventorySchemaMigration.MESSAGING_SQL);
        InventoryJdbcStore store = new InventoryJdbcStore(jdbcTemplate, outbox);
        IInventoryUnitOfWork uow = new IInventoryUnitOfWork() {
            @Override
            public <T> T inTransaction(java.util.function.Supplier<T> action) {
                return transactionTemplate.execute(status -> action.get());
            }
        };
        InventoryApplicationFacade facade = new InventoryApplicationFacade(store, store, dateTimeProvider, uow);

        registerInbox(subscriptionRegistry, "inventory.product-published",
                ProductPublishedIntegrationEvent.class, new InventoryEventHandlers.ProductPublishedHandler(facade),
                jdbcTemplate, transactionTemplate, outboxSerializer);
        registerInbox(subscriptionRegistry, "inventory.product-discontinued",
                ProductDiscontinuedIntegrationEvent.class, new InventoryEventHandlers.ProductDiscontinuedHandler(facade),
                jdbcTemplate, transactionTemplate, outboxSerializer);
        registerInbox(subscriptionRegistry, "inventory.order-placed",
                OrderPlacedIntegrationEvent.class, new InventoryEventHandlers.OrderPlacedHandler(facade),
                jdbcTemplate, transactionTemplate, outboxSerializer);
        registerInbox(subscriptionRegistry, "inventory.order-cancelled",
                OrderCancelledIntegrationEvent.class, new InventoryEventHandlers.OrderCancelledHandler(facade),
                jdbcTemplate, transactionTemplate, outboxSerializer);
        registerInbox(subscriptionRegistry, "inventory.shipment-dispatched",
                ShipmentDispatchedIntegrationEvent.class, new InventoryEventHandlers.ShipmentDispatchedHandler(facade),
                jdbcTemplate, transactionTemplate, outboxSerializer);

        return facade;
    }

    @Bean(destroyMethod = "close")
    public ModuleOutboxWorker inventoryOutboxWorker(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            OutboxWakeupSignal inventoryOutboxSignal,
            OutboxSerializer outboxSerializer,
            OutboxActivityTracker activityTracker,
            IEventBus eventBus) {
        return new ModuleOutboxWorker(
                "InventoryDbContext",
                jdbcTemplate,
                transactionTemplate,
                inventoryOutboxSignal,
                outboxSerializer,
                activityTracker,
                InventorySchemaMigration.MESSAGING_SQL,
                InventoryEventHandlers.domainHandlers(eventBus));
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
                inner, jdbc, tx, serializer, InventorySchemaMigration.MESSAGING_SQL);
        registry.subscribe(eventType, subscriptionName, inner.getClass().getSimpleName(), decorated);
    }
}
