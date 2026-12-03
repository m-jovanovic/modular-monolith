package io.orbit.modules.orders.infrastructure;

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
import io.orbit.modules.catalog.publicapi.ICatalogPublicApi;
import io.orbit.modules.inventory.integrationevents.OrderStockRejectedIntegrationEvent;
import io.orbit.modules.inventory.integrationevents.OrderStockReservedIntegrationEvent;
import io.orbit.modules.orders.application.OrdersApplicationFacade;
import io.orbit.modules.orders.application.OrdersEventHandlers;
import io.orbit.modules.orders.domain.OrdersDomainTypes.IOrdersUnitOfWork;
import io.orbit.modules.orders.domain.OrdersDomainTypes.OrderCancelledDomainEvent;
import io.orbit.modules.orders.domain.OrdersDomainTypes.OrderPlacedDomainEvent;
import io.orbit.modules.shipments.integrationevents.ShipmentDeliveredIntegrationEvent;
import io.orbit.modules.shipments.integrationevents.ShipmentDispatchedIntegrationEvent;
import io.orbit.modules.users.integrationevents.UserProfileUpdatedIntegrationEvent;
import io.orbit.modules.users.integrationevents.UserRegisteredIntegrationEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration
public class OrdersModuleConfiguration {

    @Bean
    public RegisteredModuleSchema ordersModuleSchema() {
        return new RegisteredModuleSchema("Orders", "orders", "OrdersDbContext");
    }

    @Bean
    public ModuleSchemaMigration ordersSchemaMigration(JdbcTemplate jdbcTemplate) {
        return new OrdersSchemaMigration(jdbcTemplate);
    }

    @Bean
    public OutboxWakeupSignal ordersOutboxSignal() {
        return new OutboxWakeupSignal();
    }

    @Bean
    public OrdersApplicationFacade ordersApplicationFacade(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            OutboxSerializer outboxSerializer,
            OutboxWakeupSignal ordersOutboxSignal,
            ICatalogPublicApi catalogPublicApi,
            IDateTimeProvider dateTimeProvider,
            TopicSubscriptionRegistry subscriptionRegistry) {
        outboxSerializer.registerDomainEvent(OrderPlacedDomainEvent.class);
        outboxSerializer.registerDomainEvent(OrderCancelledDomainEvent.class);

        ModuleOutboxSupport outbox = new ModuleOutboxSupport(
                jdbcTemplate, outboxSerializer, ordersOutboxSignal, OrdersSchemaMigration.MESSAGING_SQL);
        OrdersJdbcStore store = new OrdersJdbcStore(jdbcTemplate, outbox);
        IOrdersUnitOfWork uow = new IOrdersUnitOfWork() {
            @Override
            public <T> T inTransaction(java.util.function.Supplier<T> action) {
                return transactionTemplate.execute(status -> action.get());
            }
        };
        OrdersApplicationFacade facade = new OrdersApplicationFacade(
                store, store, store, catalogPublicApi, dateTimeProvider, uow);

        registerInbox(subscriptionRegistry, "orders.user-registered",
                UserRegisteredIntegrationEvent.class, new OrdersEventHandlers.UserRegisteredHandler(facade),
                jdbcTemplate, transactionTemplate, outboxSerializer);
        registerInbox(subscriptionRegistry, "orders.user-profile-updated",
                UserProfileUpdatedIntegrationEvent.class, new OrdersEventHandlers.UserProfileUpdatedHandler(facade),
                jdbcTemplate, transactionTemplate, outboxSerializer);
        registerInbox(subscriptionRegistry, "orders.order-stock-reserved",
                OrderStockReservedIntegrationEvent.class, new OrdersEventHandlers.OrderStockReservedHandler(facade),
                jdbcTemplate, transactionTemplate, outboxSerializer);
        registerInbox(subscriptionRegistry, "orders.order-stock-rejected",
                OrderStockRejectedIntegrationEvent.class, new OrdersEventHandlers.OrderStockRejectedHandler(facade),
                jdbcTemplate, transactionTemplate, outboxSerializer);
        registerInbox(subscriptionRegistry, "orders.shipment-dispatched",
                ShipmentDispatchedIntegrationEvent.class, new OrdersEventHandlers.ShipmentDispatchedHandler(facade),
                jdbcTemplate, transactionTemplate, outboxSerializer);
        registerInbox(subscriptionRegistry, "orders.shipment-delivered",
                ShipmentDeliveredIntegrationEvent.class, new OrdersEventHandlers.ShipmentDeliveredHandler(facade),
                jdbcTemplate, transactionTemplate, outboxSerializer);

        return facade;
    }

    @Bean(destroyMethod = "close")
    public ModuleOutboxWorker ordersOutboxWorker(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            OutboxWakeupSignal ordersOutboxSignal,
            OutboxSerializer outboxSerializer,
            OutboxActivityTracker activityTracker,
            IEventBus eventBus) {
        return new ModuleOutboxWorker(
                "OrdersDbContext",
                jdbcTemplate,
                transactionTemplate,
                ordersOutboxSignal,
                outboxSerializer,
                activityTracker,
                OrdersSchemaMigration.MESSAGING_SQL,
                OrdersEventHandlers.domainHandlers(eventBus));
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
                inner, jdbc, tx, serializer, OrdersSchemaMigration.MESSAGING_SQL);
        registry.subscribe(eventType, subscriptionName, inner.getClass().getSimpleName(), decorated);
    }
}
