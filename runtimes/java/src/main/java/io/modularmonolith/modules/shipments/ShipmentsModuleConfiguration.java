package io.modularmonolith.modules.shipments;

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
import io.modularmonolith.modules.shipments.database.ShipmentsDb;
import io.modularmonolith.modules.shipments.database.ShipmentsReadQueries;
import io.modularmonolith.modules.shipments.database.ShipmentsSchemaMigration;
import io.modularmonolith.modules.shipments.features.ConfirmShipmentDelivery.ConfirmShipmentDeliveryCommandHandler;
import io.modularmonolith.modules.shipments.features.DispatchShipment.DispatchShipmentCommandHandler;
import io.modularmonolith.modules.shipments.features.GetShipmentById.GetShipmentByIdQueryHandler;
import io.modularmonolith.modules.shipments.features.GetShipments.GetShipmentsQueryHandler;
import io.modularmonolith.modules.shipments.features.MarkShipmentPacked.MarkShipmentPackedCommandHandler;
import io.modularmonolith.modules.shipments.features.StartShipmentPicking.StartShipmentPickingCommandHandler;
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
    public ShipmentsDb shipmentsDb(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            OutboxSerializer outboxSerializer,
            OutboxWakeupSignal shipmentsOutboxSignal) {
        return new ShipmentsDb(jdbcTemplate, transactionTemplate, new ModuleOutboxSupport(
                jdbcTemplate, outboxSerializer, shipmentsOutboxSignal, ShipmentsSchemaMigration.SCHEMA));
    }

    @Bean
    public ShipmentsReadQueries shipmentsReadQueries(JdbcTemplate jdbcTemplate) {
        return new ShipmentsReadQueries(jdbcTemplate);
    }

    @Bean
    public ShipmentsModule shipmentsApplicationFacade(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            OutboxSerializer outboxSerializer,
            ShipmentsDb shipmentsDb,
            StartShipmentPickingCommandHandler startPickingHandler,
            Clock dateTimeProvider,
            EventBusSubscriptions subscriptions) {
        ShipmentsModule facade = new ShipmentsModule(startPickingHandler, dateTimeProvider, shipmentsDb);
        ShipmentsInboxRegistrar.registerAll(
                subscriptions, facade, new Inbox(ShipmentsSchemaMigration.SCHEMA, jdbcTemplate, transactionTemplate, outboxSerializer));
        return facade;
    }

    @Bean(destroyMethod = "close")
    public OutboxProcessor shipmentsOutboxWorker(
            OutboxOptions outboxOptions,
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            OutboxWakeupSignal shipmentsOutboxSignal,
            OutboxSerializer outboxSerializer,
            OutboxActivityTracker activityTracker,
            IEventBus eventBus) {
        return new OutboxProcessor(
                ShipmentsSchemaMigration.SCHEMA,
                "ShipmentsDbContext",
                jdbcTemplate,
                transactionTemplate,
                shipmentsOutboxSignal,
                outboxSerializer,
                activityTracker,
                outboxOptions,
                ShipmentsModule.domainEventHandlers(eventBus));
    }

    @Bean
    public ConfirmShipmentDeliveryCommandHandler shipmentsConfirmDeliveryHandler(Clock dateTimeProvider, ShipmentsDb shipmentsDb) {
        return new ConfirmShipmentDeliveryCommandHandler(dateTimeProvider, shipmentsDb);
    }

    @Bean
    public DispatchShipmentCommandHandler shipmentsDispatchHandler(Clock dateTimeProvider, ShipmentsDb shipmentsDb) {
        return new DispatchShipmentCommandHandler(dateTimeProvider, shipmentsDb);
    }

    @Bean
    public GetShipmentByIdQueryHandler shipmentsGetShipmentByIdHandler(ShipmentsReadQueries shipmentsReadQueries) {
        return new GetShipmentByIdQueryHandler(shipmentsReadQueries);
    }

    @Bean
    public GetShipmentsQueryHandler shipmentsGetShipmentsHandler(ShipmentsReadQueries shipmentsReadQueries) {
        return new GetShipmentsQueryHandler(shipmentsReadQueries);
    }

    @Bean
    public MarkShipmentPackedCommandHandler shipmentsMarkPackedHandler(Clock dateTimeProvider, ShipmentsDb shipmentsDb) {
        return new MarkShipmentPackedCommandHandler(dateTimeProvider, shipmentsDb);
    }

    @Bean
    public StartShipmentPickingCommandHandler shipmentsStartPickingHandler(Clock dateTimeProvider, ShipmentsDb shipmentsDb) {
        return new StartShipmentPickingCommandHandler(dateTimeProvider, shipmentsDb);
    }
}
