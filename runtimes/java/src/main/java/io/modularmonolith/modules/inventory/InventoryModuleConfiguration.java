package io.modularmonolith.modules.inventory;

import io.modularmonolith.common.application.IDateTimeProvider;
import io.modularmonolith.common.application.IEventBus;
import io.modularmonolith.common.eventbus.TopicSubscriptionRegistry;
import io.modularmonolith.common.infrastructure.ModuleOutboxSupport;
import io.modularmonolith.common.infrastructure.ModuleOutboxWorker;
import io.modularmonolith.common.infrastructure.ModuleSchemaMigration;
import io.modularmonolith.common.infrastructure.OutboxActivityTracker;
import io.modularmonolith.common.infrastructure.OutboxSerializer;
import io.modularmonolith.common.infrastructure.OutboxWakeupSignal;
import io.modularmonolith.common.infrastructure.RegisteredModuleSchema;
import io.modularmonolith.modules.inventory.database.InventoryDb;
import io.modularmonolith.modules.inventory.database.InventoryReadQueries;
import io.modularmonolith.modules.inventory.database.InventorySchemaMigration;
import io.modularmonolith.modules.inventory.database.PurchaseOrderRepository;
import io.modularmonolith.modules.inventory.database.StockRepository;
import io.modularmonolith.modules.inventory.database.StockReservationRepository;
import io.modularmonolith.modules.inventory.domain.reservations.OrderStockRejectedDomainEvent;
import io.modularmonolith.modules.inventory.domain.reservations.OrderStockReservedDomainEvent;
import io.modularmonolith.modules.inventory.domain.stock.LowStockDetectedDomainEvent;
import io.modularmonolith.modules.inventory.features.AdjustStock.AdjustStockCommandHandler;
import io.modularmonolith.modules.inventory.features.CancelPurchaseOrder.CancelPurchaseOrderHandler;
import io.modularmonolith.modules.inventory.features.CreatePurchaseOrder.CreatePurchaseOrderHandler;
import io.modularmonolith.modules.inventory.features.GetStockByProduct.GetStockByProductQueryHandler;
import io.modularmonolith.modules.inventory.features.GetStockItems.GetStockItemsQueryHandler;
import io.modularmonolith.modules.inventory.features.GetStockMovements.GetStockMovementsQueryHandler;
import io.modularmonolith.modules.inventory.features.ListPurchaseOrders.ListPurchaseOrdersHandler;
import io.modularmonolith.modules.inventory.features.ReceivePurchaseOrder.ReceivePurchaseOrderHandler;
import io.modularmonolith.modules.inventory.features.RestockItem.RestockItemCommandHandler;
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
    public InventoryModule inventoryApplicationFacade(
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
        InventoryModule facade = new InventoryModule(
                new StockRepository(jdbcTemplate, outbox),
                new StockReservationRepository(jdbcTemplate, outbox),
                new PurchaseOrderRepository(jdbcTemplate),
                new InventoryReadQueries(jdbcTemplate),
                dateTimeProvider,
                new InventoryDb(transactionTemplate));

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
                InventoryModule.domainEventHandlers(eventBus));
    }

    @Bean
    public AdjustStockCommandHandler inventoryAdjustHandler(InventoryModule module) {
        return module.adjustHandler();
    }

    @Bean
    public CancelPurchaseOrderHandler inventoryCancelPurchaseOrder(InventoryModule module) {
        return module.cancelPurchaseOrderHandler();
    }

    @Bean
    public CreatePurchaseOrderHandler inventoryCreatePurchaseOrder(InventoryModule module) {
        return module.createPurchaseOrderHandler();
    }

    @Bean
    public GetStockMovementsQueryHandler inventoryGetMovementsHandler(InventoryModule module) {
        return module.getMovementsHandler();
    }

    @Bean
    public GetStockByProductQueryHandler inventoryGetStockByProductHandler(InventoryModule module) {
        return module.getStockByProductHandler();
    }

    @Bean
    public GetStockItemsQueryHandler inventoryGetStockItemsHandler(InventoryModule module) {
        return module.getStockItemsHandler();
    }

    @Bean
    public ListPurchaseOrdersHandler inventoryListPurchaseOrders(InventoryModule module) {
        return module.listPurchaseOrdersHandler();
    }

    @Bean
    public ReceivePurchaseOrderHandler inventoryReceivePurchaseOrder(InventoryModule module) {
        return module.receivePurchaseOrderHandler();
    }

    @Bean
    public RestockItemCommandHandler inventoryRestockHandler(InventoryModule module) {
        return module.restockHandler();
    }
}
