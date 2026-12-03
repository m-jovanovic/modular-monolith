package io.orbit.modules.shipments.infrastructure;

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
import io.orbit.modules.inventory.integrationevents.OrderStockReservedIntegrationEvent;
import io.orbit.modules.orders.integrationevents.OrderCancelledIntegrationEvent;
import io.orbit.modules.shipments.application.ShipmentsApplicationFacade;
import io.orbit.modules.shipments.domain.ShipmentsDomainTypes.IShipmentsUnitOfWork;
import io.orbit.modules.shipments.domain.ShipmentsDomainTypes.ShipmentDeliveredDomainEvent;
import io.orbit.modules.shipments.domain.ShipmentsDomainTypes.ShipmentDispatchedDomainEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration
public class ShipmentsModuleConfiguration {

    @Bean
    public RegisteredModuleSchema shipmentsModuleSchema() {
        return new RegisteredModuleSchema("Shipments", "shipments", "ShipmentsDbContext");
    }

    @Bean
    public ModuleSchemaMigration shipmentsSchemaMigration(JdbcTemplate jdbcTemplate) {
        return new ShipmentsSchemaMigration(jdbcTemplate);
    }

    @Bean
    public OutboxWakeupSignal shipmentsOutboxSignal() {
        return new OutboxWakeupSignal();
    }

    @Bean
    public ShipmentsApplicationFacade shipmentsApplicationFacade(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            OutboxSerializer outboxSerializer,
            OutboxWakeupSignal shipmentsOutboxSignal,
            IDateTimeProvider dateTimeProvider,
            TopicSubscriptionRegistry subscriptionRegistry) {
        outboxSerializer.registerDomainEvent(ShipmentDispatchedDomainEvent.class);
        outboxSerializer.registerDomainEvent(ShipmentDeliveredDomainEvent.class);

        ModuleOutboxSupport outbox = new ModuleOutboxSupport(
                jdbcTemplate, outboxSerializer, shipmentsOutboxSignal, ShipmentsSchemaMigration.MESSAGING_SQL);
        ShipmentsJdbcStore store = new ShipmentsJdbcStore(jdbcTemplate, outbox);
        IShipmentsUnitOfWork uow = new IShipmentsUnitOfWork() {
            @Override
            public <T> T inTransaction(java.util.function.Supplier<T> action) {
                return transactionTemplate.execute(status -> action.get());
            }
        };
        ShipmentsApplicationFacade facade = new ShipmentsApplicationFacade(store, store, dateTimeProvider, uow);

        registerInbox(subscriptionRegistry, "shipments.order-stock-reserved",
                OrderStockReservedIntegrationEvent.class, new ShipmentsApplicationFacade.OrderStockReservedHandler(facade),
                jdbcTemplate, transactionTemplate, outboxSerializer);
        registerInbox(subscriptionRegistry, "shipments.order-cancelled",
                OrderCancelledIntegrationEvent.class, new ShipmentsApplicationFacade.OrderCancelledHandler(facade),
                jdbcTemplate, transactionTemplate, outboxSerializer);

        return facade;
    }

    @Bean(destroyMethod = "close")
    public ModuleOutboxWorker shipmentsOutboxWorker(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            OutboxWakeupSignal shipmentsOutboxSignal,
            OutboxSerializer outboxSerializer,
            OutboxActivityTracker activityTracker,
            IEventBus eventBus) {
        return new ModuleOutboxWorker(
                "ShipmentsDbContext",
                jdbcTemplate,
                transactionTemplate,
                shipmentsOutboxSignal,
                outboxSerializer,
                activityTracker,
                ShipmentsSchemaMigration.MESSAGING_SQL,
                ShipmentsApplicationFacade.domainHandlers(eventBus));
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
                inner, jdbc, tx, serializer, ShipmentsSchemaMigration.MESSAGING_SQL);
        registry.subscribe(eventType, subscriptionName, inner.getClass().getSimpleName(), decorated);
    }
}
