package io.orbit.modules.orders.infrastructure;

import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.IEventBus;
import io.orbit.common.eventbus.TopicSubscriptionRegistry;
import io.orbit.common.infrastructure.ModuleOutboxSupport;
import io.orbit.common.infrastructure.ModuleOutboxWorker;
import io.orbit.common.infrastructure.ModuleSchemaMigration;
import io.orbit.common.infrastructure.OutboxActivityTracker;
import io.orbit.common.infrastructure.OutboxSerializer;
import io.orbit.common.infrastructure.OutboxWakeupSignal;
import io.orbit.common.infrastructure.RegisteredModuleSchema;
import io.orbit.modules.catalog.publicapi.ICatalogPublicApi;
import io.orbit.modules.orders.application.OrdersApplicationFacade;
import io.orbit.modules.orders.domain.orders.OrderCancelledDomainEvent;
import io.orbit.modules.orders.domain.orders.OrderPlacedDomainEvent;
import io.orbit.modules.orders.infrastructure.customers.CustomerJdbcRepository;
import io.orbit.modules.orders.infrastructure.database.OrdersReadQueriesJdbc;
import io.orbit.modules.orders.infrastructure.database.OrdersSchemaMigration;
import io.orbit.modules.orders.infrastructure.database.OrdersUnitOfWork;
import io.orbit.modules.orders.infrastructure.inbox.OrdersInboxRegistrar;
import io.orbit.modules.orders.infrastructure.orders.OrderJdbcRepository;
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
        OrdersApplicationFacade facade = new OrdersApplicationFacade(
                new CustomerJdbcRepository(jdbcTemplate, outbox),
                new OrderJdbcRepository(jdbcTemplate, outbox),
                new OrdersReadQueriesJdbc(jdbcTemplate),
                catalogPublicApi,
                dateTimeProvider,
                new OrdersUnitOfWork(transactionTemplate));

        OrdersInboxRegistrar.registerAll(
                subscriptionRegistry, facade, jdbcTemplate, transactionTemplate, outboxSerializer);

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
                OrdersApplicationFacade.domainEventHandlers(eventBus));
    }
}
