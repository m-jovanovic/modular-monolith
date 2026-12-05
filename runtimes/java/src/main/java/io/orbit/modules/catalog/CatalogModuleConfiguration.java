package io.orbit.modules.catalog;

import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.IEventBus;
import io.orbit.common.infrastructure.ModuleOutboxSupport;
import io.orbit.common.infrastructure.ModuleOutboxWorker;
import io.orbit.common.infrastructure.ModuleSchemaMigration;
import io.orbit.common.infrastructure.OutboxActivityTracker;
import io.orbit.common.infrastructure.OutboxSerializer;
import io.orbit.common.infrastructure.OutboxWakeupSignal;
import io.orbit.common.infrastructure.RegisteredModuleSchema;
import io.orbit.modules.catalog.contracts.ICatalogPublicApi;
import io.orbit.modules.catalog.database.CatalogDb;
import io.orbit.modules.catalog.database.CatalogPublicApiJdbc;
import io.orbit.modules.catalog.database.CatalogReadQueries;
import io.orbit.modules.catalog.database.CatalogSchemaMigration;
import io.orbit.modules.catalog.database.CategoryRepository;
import io.orbit.modules.catalog.database.ProductRepository;
import io.orbit.modules.catalog.domain.products.ProductDiscontinuedDomainEvent;
import io.orbit.modules.catalog.domain.products.ProductPriceUpdatedDomainEvent;
import io.orbit.modules.catalog.domain.products.ProductPublishedDomainEvent;
import io.orbit.modules.catalog.features.CreateCategory.CreateCategoryCommandHandler;
import io.orbit.modules.catalog.features.CreateProduct.CreateProductCommandHandler;
import io.orbit.modules.catalog.features.DiscontinueProduct.DiscontinueProductCommandHandler;
import io.orbit.modules.catalog.features.GetCategories.GetCategoriesQueryHandler;
import io.orbit.modules.catalog.features.GetProductById.GetProductByIdQueryHandler;
import io.orbit.modules.catalog.features.PublishProduct.PublishProductCommandHandler;
import io.orbit.modules.catalog.features.SearchProducts.SearchProductsQueryHandler;
import io.orbit.modules.catalog.features.UpdateProductDetails.UpdateProductDetailsCommandHandler;
import io.orbit.modules.catalog.features.UpdateProductPrice.UpdateProductPriceCommandHandler;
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
    public CatalogModule catalogApplicationFacade(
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

        return new CatalogModule(
                new CategoryRepository(jdbcTemplate, outboxSupport),
                new ProductRepository(jdbcTemplate, outboxSupport),
                new CatalogReadQueries(jdbcTemplate),
                dateTimeProvider,
                new CatalogDb(transactionTemplate),
                eventBus);
    }

    @Bean(destroyMethod = "close")
    public ModuleOutboxWorker catalogOutboxWorker(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            OutboxWakeupSignal catalogOutboxSignal,
            OutboxSerializer outboxSerializer,
            OutboxActivityTracker activityTracker,
            CatalogModule catalogFacade) {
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

    @Bean
    public CreateCategoryCommandHandler catalogCreateCategoryHandler(CatalogModule module) {
        return module.createCategoryHandler();
    }

    @Bean
    public CreateProductCommandHandler catalogCreateProductHandler(CatalogModule module) {
        return module.createProductHandler();
    }

    @Bean
    public DiscontinueProductCommandHandler catalogDiscontinueProductHandler(CatalogModule module) {
        return module.discontinueProductHandler();
    }

    @Bean
    public GetCategoriesQueryHandler catalogGetCategoriesHandler(CatalogModule module) {
        return module.getCategoriesHandler();
    }

    @Bean
    public GetProductByIdQueryHandler catalogGetProductByIdHandler(CatalogModule module) {
        return module.getProductByIdHandler();
    }

    @Bean
    public PublishProductCommandHandler catalogPublishProductHandler(CatalogModule module) {
        return module.publishProductHandler();
    }

    @Bean
    public SearchProductsQueryHandler catalogSearchProductsHandler(CatalogModule module) {
        return module.searchProductsHandler();
    }

    @Bean
    public UpdateProductDetailsCommandHandler catalogUpdateDetailsHandler(CatalogModule module) {
        return module.updateDetailsHandler();
    }

    @Bean
    public UpdateProductPriceCommandHandler catalogUpdatePriceHandler(CatalogModule module) {
        return module.updatePriceHandler();
    }
}
