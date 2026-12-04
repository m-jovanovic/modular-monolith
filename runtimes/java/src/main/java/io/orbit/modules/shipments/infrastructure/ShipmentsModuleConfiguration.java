package io.orbit.modules.shipments.infrastructure;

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
import io.orbit.modules.shipments.application.ShipmentsApplicationFacade;
import io.orbit.modules.shipments.domain.shipments.ShipmentDeliveredDomainEvent;
import io.orbit.modules.shipments.domain.shipments.ShipmentDispatchedDomainEvent;
import io.orbit.modules.shipments.infrastructure.database.ShipmentsReadQueriesJdbc;
import io.orbit.modules.shipments.infrastructure.database.ShipmentsSchemaMigration;
import io.orbit.modules.shipments.infrastructure.database.ShipmentsUnitOfWork;
import io.orbit.modules.shipments.infrastructure.inbox.ShipmentsInboxRegistrar;
import io.orbit.modules.shipments.infrastructure.shipments.ShipmentJdbcRepository;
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
        ShipmentsApplicationFacade facade = new ShipmentsApplicationFacade(
                new ShipmentJdbcRepository(jdbcTemplate, outbox),
                new ShipmentsReadQueriesJdbc(jdbcTemplate),
                dateTimeProvider,
                new ShipmentsUnitOfWork(transactionTemplate));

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
                ShipmentsApplicationFacade.domainEventHandlers(eventBus));
    }
}
