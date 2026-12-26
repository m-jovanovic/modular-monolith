package io.modularmonolith.modules.catalog;

import io.modularmonolith.common.Clock;
import io.modularmonolith.common.ModuleSchemaMigration;
import io.modularmonolith.common.RegisteredModuleSchema;
import io.modularmonolith.common.eventbus.IEventBus;
import io.modularmonolith.common.outbox.ModuleOutboxSupport;
import io.modularmonolith.common.outbox.OutboxActivityTracker;
import io.modularmonolith.common.outbox.OutboxOptions;
import io.modularmonolith.common.outbox.OutboxProcessor;
import io.modularmonolith.common.outbox.OutboxSerializer;
import io.modularmonolith.common.outbox.OutboxWakeupSignal;
import io.modularmonolith.modules.catalog.contracts.ICatalogPublicApi;
import io.modularmonolith.modules.catalog.database.CatalogDb;
import io.modularmonolith.modules.catalog.database.CatalogPublicApiJdbc;
import io.modularmonolith.modules.catalog.database.CatalogReadQueries;
import io.modularmonolith.modules.catalog.database.CatalogSchemaMigration;
import io.modularmonolith.modules.catalog.features.CreateCategory.CreateCategoryCommandHandler;
import io.modularmonolith.modules.catalog.features.CreateProduct.CreateProductCommandHandler;
import io.modularmonolith.modules.catalog.features.DiscontinueProduct.DiscontinueProductCommandHandler;
import io.modularmonolith.modules.catalog.features.GetCategories.GetCategoriesQueryHandler;
import io.modularmonolith.modules.catalog.features.GetProductById.GetProductByIdQueryHandler;
import io.modularmonolith.modules.catalog.features.PublishProduct.PublishProductCommandHandler;
import io.modularmonolith.modules.catalog.features.SearchProducts.SearchProductsQueryHandler;
import io.modularmonolith.modules.catalog.features.UpdateProductDetails.UpdateProductDetailsCommandHandler;
import io.modularmonolith.modules.catalog.features.UpdateProductPrice.UpdateProductPriceCommandHandler;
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
    public CatalogDb catalogDb(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            OutboxSerializer outboxSerializer,
            OutboxWakeupSignal catalogOutboxSignal) {
        return new CatalogDb(jdbcTemplate, transactionTemplate, new ModuleOutboxSupport(
                jdbcTemplate, outboxSerializer, catalogOutboxSignal, CatalogSchemaMigration.SCHEMA));
    }

    @Bean
    public CatalogReadQueries catalogReadQueries(JdbcTemplate jdbcTemplate, TransactionTemplate transactionTemplate) {
        return new CatalogReadQueries(jdbcTemplate, transactionTemplate);
    }

    @Bean
    public CatalogModule catalogApplicationFacade(
            CreateCategoryCommandHandler createCategoryHandler,
            GetCategoriesQueryHandler getCategoriesHandler,
            CreateProductCommandHandler createProductHandler,
            IEventBus eventBus) {
        return new CatalogModule(createCategoryHandler, getCategoriesHandler, createProductHandler, eventBus);
    }

    @Bean(destroyMethod = "close")
    public OutboxProcessor catalogOutboxWorker(
            OutboxOptions outboxOptions,
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            OutboxWakeupSignal catalogOutboxSignal,
            OutboxSerializer outboxSerializer,
            OutboxActivityTracker activityTracker,
            CatalogModule catalogFacade) {
        return new OutboxProcessor(
                CatalogSchemaMigration.SCHEMA,
                "CatalogDbContext",
                jdbcTemplate,
                transactionTemplate,
                catalogOutboxSignal,
                outboxSerializer,
                activityTracker,
                outboxOptions,
                catalogFacade.domainEventHandlers());
    }

    @Bean
    public CreateCategoryCommandHandler catalogCreateCategoryHandler(Clock dateTimeProvider, CatalogDb catalogDb) {
        return new CreateCategoryCommandHandler(dateTimeProvider, catalogDb);
    }

    @Bean
    public CreateProductCommandHandler catalogCreateProductHandler(Clock dateTimeProvider, CatalogDb catalogDb) {
        return new CreateProductCommandHandler(dateTimeProvider, catalogDb);
    }

    @Bean
    public DiscontinueProductCommandHandler catalogDiscontinueProductHandler(Clock dateTimeProvider, CatalogDb catalogDb) {
        return new DiscontinueProductCommandHandler(dateTimeProvider, catalogDb);
    }

    @Bean
    public GetCategoriesQueryHandler catalogGetCategoriesHandler(CatalogReadQueries catalogReadQueries) {
        return new GetCategoriesQueryHandler(catalogReadQueries);
    }

    @Bean
    public GetProductByIdQueryHandler catalogGetProductByIdHandler(CatalogReadQueries catalogReadQueries) {
        return new GetProductByIdQueryHandler(catalogReadQueries);
    }

    @Bean
    public PublishProductCommandHandler catalogPublishProductHandler(Clock dateTimeProvider, CatalogDb catalogDb) {
        return new PublishProductCommandHandler(dateTimeProvider, catalogDb);
    }

    @Bean
    public SearchProductsQueryHandler catalogSearchProductsHandler(CatalogReadQueries catalogReadQueries) {
        return new SearchProductsQueryHandler(catalogReadQueries);
    }

    @Bean
    public UpdateProductDetailsCommandHandler catalogUpdateDetailsHandler(Clock dateTimeProvider, CatalogDb catalogDb) {
        return new UpdateProductDetailsCommandHandler(dateTimeProvider, catalogDb);
    }

    @Bean
    public UpdateProductPriceCommandHandler catalogUpdatePriceHandler(Clock dateTimeProvider, CatalogDb catalogDb) {
        return new UpdateProductPriceCommandHandler(dateTimeProvider, catalogDb);
    }
}
