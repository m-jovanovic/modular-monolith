package io.orbit.modules.orders;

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
import io.orbit.modules.catalog.contracts.ICatalogPublicApi;
import io.orbit.modules.orders.database.CustomerRepository;
import io.orbit.modules.orders.database.OrderRepository;
import io.orbit.modules.orders.database.OrdersDb;
import io.orbit.modules.orders.database.OrdersReadQueries;
import io.orbit.modules.orders.database.OrdersSchemaMigration;
import io.orbit.modules.orders.domain.orders.OrderCancelledDomainEvent;
import io.orbit.modules.orders.domain.orders.OrderPlacedDomainEvent;
import io.orbit.modules.orders.features.CancelOrder.CancelOrderCommandHandler;
import io.orbit.modules.orders.features.GetOrderById.GetOrderByIdQueryHandler;
import io.orbit.modules.orders.features.GetOrders.GetOrdersQueryHandler;
import io.orbit.modules.orders.features.GetOrdersOverview.GetOrdersOverviewQueryHandler;
import io.orbit.modules.orders.features.PlaceOrder.PlaceOrderCommandHandler;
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
    public OrdersModule ordersApplicationFacade(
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
        OrdersModule facade = new OrdersModule(
                new CustomerRepository(jdbcTemplate, outbox),
                new OrderRepository(jdbcTemplate, outbox),
                new OrdersReadQueries(jdbcTemplate),
                catalogPublicApi,
                dateTimeProvider,
                new OrdersDb(transactionTemplate));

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
                OrdersModule.domainEventHandlers(eventBus));
    }

    @Bean
    public CancelOrderCommandHandler ordersCancelOrderHandler(OrdersModule module) {
        return module.cancelOrderHandler();
    }

    @Bean
    public GetOrderByIdQueryHandler ordersGetOrderByIdHandler(OrdersModule module) {
        return module.getOrderByIdHandler();
    }

    @Bean
    public GetOrdersQueryHandler ordersGetOrdersHandler(OrdersModule module) {
        return module.getOrdersHandler();
    }

    @Bean
    public GetOrdersOverviewQueryHandler ordersGetOverviewHandler(OrdersModule module) {
        return module.getOverviewHandler();
    }

    @Bean
    public PlaceOrderCommandHandler ordersPlaceOrderHandler(OrdersModule module) {
        return module.placeOrderHandler();
    }
}
