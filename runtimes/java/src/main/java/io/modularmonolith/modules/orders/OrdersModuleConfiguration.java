package io.modularmonolith.modules.orders;

import io.modularmonolith.common.Clock;
import io.modularmonolith.common.ModuleSchemaMigration;
import io.modularmonolith.common.RegisteredModuleSchema;
import io.modularmonolith.common.eventbus.EventBusSubscriptions;
import io.modularmonolith.common.eventbus.IEventBus;
import io.modularmonolith.common.inbox.Inbox;
import io.modularmonolith.common.outbox.ModuleOutboxSupport;
import io.modularmonolith.common.outbox.OutboxActivityTracker;
import io.modularmonolith.common.outbox.OutboxOptions;
import io.modularmonolith.common.outbox.OutboxProcessor;
import io.modularmonolith.common.outbox.OutboxSerializer;
import io.modularmonolith.common.outbox.OutboxWakeupSignal;
import io.modularmonolith.modules.catalog.contracts.ICatalogPublicApi;
import io.modularmonolith.modules.orders.database.OrdersDb;
import io.modularmonolith.modules.orders.database.OrdersReadQueries;
import io.modularmonolith.modules.orders.database.OrdersSchemaMigration;
import io.modularmonolith.modules.orders.features.CancelOrder.CancelOrderCommandHandler;
import io.modularmonolith.modules.orders.features.GetOrderById.GetOrderByIdQueryHandler;
import io.modularmonolith.modules.orders.features.GetOrders.GetOrdersQueryHandler;
import io.modularmonolith.modules.orders.features.GetOrdersOverview.GetOrdersOverviewQueryHandler;
import io.modularmonolith.modules.orders.features.PlaceOrder.PlaceOrderCommandHandler;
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
    public OrdersDb ordersDb(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            OutboxSerializer outboxSerializer,
            OutboxWakeupSignal ordersOutboxSignal) {
        return new OrdersDb(jdbcTemplate, transactionTemplate, new ModuleOutboxSupport(
                jdbcTemplate, outboxSerializer, ordersOutboxSignal, OrdersSchemaMigration.SCHEMA));
    }

    @Bean
    public OrdersReadQueries ordersReadQueries(JdbcTemplate jdbcTemplate) {
        return new OrdersReadQueries(jdbcTemplate);
    }

    @Bean
    public OrdersModule ordersApplicationFacade(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            OutboxSerializer outboxSerializer,
            OrdersDb ordersDb,
            PlaceOrderCommandHandler placeOrderHandler,
            Clock dateTimeProvider,
            EventBusSubscriptions subscriptions) {
        OrdersModule facade = new OrdersModule(placeOrderHandler, dateTimeProvider, ordersDb);
        OrdersInboxRegistrar.registerAll(
                subscriptions, facade, new Inbox(OrdersSchemaMigration.SCHEMA, jdbcTemplate, transactionTemplate, outboxSerializer));
        return facade;
    }

    @Bean(destroyMethod = "close")
    public OutboxProcessor ordersOutboxWorker(
            OutboxOptions outboxOptions,
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            OutboxWakeupSignal ordersOutboxSignal,
            OutboxSerializer outboxSerializer,
            OutboxActivityTracker activityTracker,
            IEventBus eventBus) {
        return new OutboxProcessor(
                OrdersSchemaMigration.SCHEMA,
                "OrdersDbContext",
                jdbcTemplate,
                transactionTemplate,
                ordersOutboxSignal,
                outboxSerializer,
                activityTracker,
                outboxOptions,
                OrdersModule.domainEventHandlers(eventBus));
    }

    @Bean
    public CancelOrderCommandHandler ordersCancelOrderHandler(Clock dateTimeProvider, OrdersDb ordersDb) {
        return new CancelOrderCommandHandler(dateTimeProvider, ordersDb);
    }

    @Bean
    public GetOrderByIdQueryHandler ordersGetOrderByIdHandler(OrdersReadQueries ordersReadQueries) {
        return new GetOrderByIdQueryHandler(ordersReadQueries);
    }

    @Bean
    public GetOrdersQueryHandler ordersGetOrdersHandler(OrdersReadQueries ordersReadQueries) {
        return new GetOrdersQueryHandler(ordersReadQueries);
    }

    @Bean
    public GetOrdersOverviewQueryHandler ordersGetOverviewHandler(OrdersReadQueries ordersReadQueries) {
        return new GetOrdersOverviewQueryHandler(ordersReadQueries);
    }

    @Bean
    public PlaceOrderCommandHandler ordersPlaceOrderHandler(
            ICatalogPublicApi catalogPublicApi, Clock dateTimeProvider, OrdersDb ordersDb) {
        return new PlaceOrderCommandHandler(catalogPublicApi, dateTimeProvider, ordersDb);
    }
}
