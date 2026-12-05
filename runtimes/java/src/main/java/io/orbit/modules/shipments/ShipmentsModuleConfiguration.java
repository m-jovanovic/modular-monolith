package io.orbit.modules.shipments;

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
import io.orbit.modules.shipments.database.ShipmentRepository;
import io.orbit.modules.shipments.database.ShipmentsDb;
import io.orbit.modules.shipments.database.ShipmentsReadQueries;
import io.orbit.modules.shipments.database.ShipmentsSchemaMigration;
import io.orbit.modules.shipments.domain.shipments.ShipmentDeliveredDomainEvent;
import io.orbit.modules.shipments.domain.shipments.ShipmentDispatchedDomainEvent;
import io.orbit.modules.shipments.features.ConfirmShipmentDelivery.ConfirmShipmentDeliveryCommandHandler;
import io.orbit.modules.shipments.features.DispatchShipment.DispatchShipmentCommandHandler;
import io.orbit.modules.shipments.features.GetShipmentById.GetShipmentByIdQueryHandler;
import io.orbit.modules.shipments.features.GetShipments.GetShipmentsQueryHandler;
import io.orbit.modules.shipments.features.MarkShipmentPacked.MarkShipmentPackedCommandHandler;
import io.orbit.modules.shipments.features.StartShipmentPicking.StartShipmentPickingCommandHandler;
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
    public ShipmentsModule shipmentsApplicationFacade(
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
        ShipmentsModule facade = new ShipmentsModule(
                new ShipmentRepository(jdbcTemplate, outbox),
                new ShipmentsReadQueries(jdbcTemplate),
                dateTimeProvider,
                new ShipmentsDb(transactionTemplate));

        ShipmentsInboxRegistrar.registerAll(
                subscriptionRegistry, facade, jdbcTemplate, transactionTemplate, outboxSerializer);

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
                ShipmentsModule.domainEventHandlers(eventBus));
    }

    @Bean
    public ConfirmShipmentDeliveryCommandHandler shipmentsConfirmDeliveryHandler(ShipmentsModule module) {
        return module.confirmDeliveryHandler();
    }

    @Bean
    public DispatchShipmentCommandHandler shipmentsDispatchHandler(ShipmentsModule module) {
        return module.dispatchHandler();
    }

    @Bean
    public GetShipmentByIdQueryHandler shipmentsGetShipmentByIdHandler(ShipmentsModule module) {
        return module.getShipmentByIdHandler();
    }

    @Bean
    public GetShipmentsQueryHandler shipmentsGetShipmentsHandler(ShipmentsModule module) {
        return module.getShipmentsHandler();
    }

    @Bean
    public MarkShipmentPackedCommandHandler shipmentsMarkPackedHandler(ShipmentsModule module) {
        return module.markPackedHandler();
    }

    @Bean
    public StartShipmentPickingCommandHandler shipmentsStartPickingHandler(ShipmentsModule module) {
        return module.startPickingHandler();
    }
}
