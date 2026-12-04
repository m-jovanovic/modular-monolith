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
import io.orbit.modules.catalog.domain.products.ProductDiscontinuedDomainEvent;
import io.orbit.modules.catalog.domain.products.ProductPriceUpdatedDomainEvent;
import io.orbit.modules.catalog.domain.products.ProductPublishedDomainEvent;
import io.orbit.modules.catalog.infrastructure.categories.CategoryJdbcRepository;
import io.orbit.modules.catalog.infrastructure.database.CatalogReadQueriesJdbc;
import io.orbit.modules.catalog.infrastructure.database.CatalogSchemaMigration;
import io.orbit.modules.catalog.infrastructure.database.CatalogUnitOfWork;
import io.orbit.modules.catalog.infrastructure.products.ProductJdbcRepository;
import io.orbit.modules.catalog.infrastructure.publicapi.CatalogPublicApiJdbc;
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
    public ICatalogPublicApi catalogPublicApi(JdbcTemplate jdbcTemplate) {
        return new CatalogPublicApiJdbc(jdbcTemplate);
    }

    @Bean
    public CatalogApplicationFacade catalogApplicationFacade(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            OutboxSerializer outboxSerializer,
            OutboxWakeupSignal catalogOutboxSignal,
            IDateTimeProvider dateTimeProvider,
            IEventBus eventBus) {
        outboxSerializer.registerDomainEvent(ProductPublishedDomainEvent.class);
        outboxSerializer.registerDomainEvent(ProductPriceUpdatedDomainEvent.class);
        outboxSerializer.registerDomainEvent(ProductDiscontinuedDomainEvent.class);

        ModuleOutboxSupport outboxSupport = new ModuleOutboxSupport(
                jdbcTemplate, outboxSerializer, catalogOutboxSignal, CatalogSchemaMigration.MESSAGING_SQL);

        return new CatalogApplicationFacade(
                new CategoryJdbcRepository(jdbcTemplate, outboxSupport),
                new ProductJdbcRepository(jdbcTemplate, outboxSupport),
                new CatalogReadQueriesJdbc(jdbcTemplate),
                dateTimeProvider,
                new CatalogUnitOfWork(transactionTemplate),
                eventBus);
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
