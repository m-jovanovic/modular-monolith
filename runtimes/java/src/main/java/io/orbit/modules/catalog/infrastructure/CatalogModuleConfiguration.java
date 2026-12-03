package io.orbit.modules.catalog.infrastructure;

import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.IEventBus;
import io.orbit.common.infrastructure.ModuleOutboxSupport;
import io.orbit.common.infrastructure.ModuleOutboxWorker;
import io.orbit.common.infrastructure.ModuleSchemaMigration;
import io.orbit.common.infrastructure.OutboxActivityTracker;
import io.orbit.common.infrastructure.OutboxSerializer;
import io.orbit.common.infrastructure.OutboxWakeupSignal;
import io.orbit.common.infrastructure.RegisteredModuleSchema;
import io.orbit.modules.catalog.application.CatalogApplicationFacade;
import io.orbit.modules.catalog.domain.CatalogDomainTypes.ICatalogUnitOfWork;
import io.orbit.modules.catalog.domain.CatalogDomainTypes.ProductDiscontinuedDomainEvent;
import io.orbit.modules.catalog.domain.CatalogDomainTypes.ProductPriceUpdatedDomainEvent;
import io.orbit.modules.catalog.domain.CatalogDomainTypes.ProductPublishedDomainEvent;
import io.orbit.modules.catalog.publicapi.ICatalogPublicApi;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration
public class CatalogModuleConfiguration {

    @Bean
    public RegisteredModuleSchema catalogModuleSchema() {
        return new RegisteredModuleSchema("Catalog", "catalog", "CatalogDbContext");
    }

    @Bean
    public ModuleSchemaMigration catalogSchemaMigration(JdbcTemplate jdbcTemplate) {
        return new CatalogSchemaMigration(jdbcTemplate);
    }

    @Bean
    public OutboxWakeupSignal catalogOutboxSignal() {
        return new OutboxWakeupSignal();
    }

    @Bean
    public CatalogJdbcStore catalogJdbcStore(
            JdbcTemplate jdbcTemplate,
            OutboxSerializer outboxSerializer,
            OutboxWakeupSignal catalogOutboxSignal) {
        outboxSerializer.registerDomainEvent(ProductPublishedDomainEvent.class);
        outboxSerializer.registerDomainEvent(ProductPriceUpdatedDomainEvent.class);
        outboxSerializer.registerDomainEvent(ProductDiscontinuedDomainEvent.class);

        ModuleOutboxSupport outboxSupport = new ModuleOutboxSupport(
                jdbcTemplate, outboxSerializer, catalogOutboxSignal, CatalogSchemaMigration.MESSAGING_SQL);
        return new CatalogJdbcStore(jdbcTemplate, outboxSupport);
    }

    @Bean
    public ICatalogPublicApi catalogPublicApi(CatalogJdbcStore catalogJdbcStore) {
        return catalogJdbcStore;
    }

    @Bean
    public CatalogApplicationFacade catalogApplicationFacade(
            CatalogJdbcStore catalogJdbcStore,
            TransactionTemplate transactionTemplate,
            IDateTimeProvider dateTimeProvider,
            IEventBus eventBus) {
        ICatalogUnitOfWork uow = new ICatalogUnitOfWork() {
            @Override
            public <T> T inTransaction(java.util.function.Supplier<T> action) {
                return transactionTemplate.execute(status -> action.get());
            }
        };
        return new CatalogApplicationFacade(
                catalogJdbcStore, catalogJdbcStore, catalogJdbcStore, dateTimeProvider, uow, eventBus);
    }

    @Bean(destroyMethod = "close")
    public ModuleOutboxWorker catalogOutboxWorker(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            OutboxWakeupSignal catalogOutboxSignal,
            OutboxSerializer outboxSerializer,
            OutboxActivityTracker activityTracker,
            CatalogApplicationFacade catalogFacade) {
        return new ModuleOutboxWorker(
                "CatalogDbContext",
                jdbcTemplate,
                transactionTemplate,
                catalogOutboxSignal,
                outboxSerializer,
                activityTracker,
                CatalogSchemaMigration.MESSAGING_SQL,
                catalogFacade.domainEventHandlers());
    }
}
