package io.orbit.modules.inventory.infrastructure;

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
import io.orbit.modules.inventory.application.InventoryApplicationFacade;
import io.orbit.modules.inventory.domain.reservations.OrderStockRejectedDomainEvent;
import io.orbit.modules.inventory.domain.reservations.OrderStockReservedDomainEvent;
import io.orbit.modules.inventory.domain.stock.LowStockDetectedDomainEvent;
import io.orbit.modules.inventory.infrastructure.database.InventoryReadQueriesJdbc;
import io.orbit.modules.inventory.infrastructure.database.InventorySchemaMigration;
import io.orbit.modules.inventory.infrastructure.database.InventoryUnitOfWork;
import io.orbit.modules.inventory.infrastructure.inbox.InventoryInboxRegistrar;
import io.orbit.modules.inventory.infrastructure.reservations.StockReservationJdbcRepository;
import io.orbit.modules.inventory.infrastructure.purchaseorders.PurchaseOrderJdbcRepository;
import io.orbit.modules.inventory.infrastructure.stock.StockJdbcRepository;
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
        InventoryApplicationFacade facade = new InventoryApplicationFacade(
                new StockJdbcRepository(jdbcTemplate, outbox),
                new StockReservationJdbcRepository(jdbcTemplate, outbox),
                new PurchaseOrderJdbcRepository(jdbcTemplate),
                new InventoryReadQueriesJdbc(jdbcTemplate),
                dateTimeProvider,
                new InventoryUnitOfWork(transactionTemplate));

        InventoryInboxRegistrar.registerAll(
                subscriptionRegistry, facade, jdbcTemplate, transactionTemplate, outboxSerializer);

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
                InventoryApplicationFacade.domainEventHandlers(eventBus));
    }
}
