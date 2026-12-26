package io.modularmonolith.modules.catalog

import io.modularmonolith.common.modules.AppModule
import io.modularmonolith.common.modules.ModuleServices
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.modules.catalog.contracts.CatalogPublicApi
import io.modularmonolith.modules.catalog.database.CatalogDb
import io.modularmonolith.modules.catalog.database.CatalogPublicQueries
import io.modularmonolith.modules.catalog.database.CatalogQueries
import io.modularmonolith.modules.catalog.features.CreateCategory
import io.modularmonolith.modules.catalog.features.CreateProduct
import io.modularmonolith.modules.catalog.features.DiscontinueProduct
import io.modularmonolith.modules.catalog.features.ProductDiscontinuedHandler
import io.modularmonolith.modules.catalog.features.ProductPriceUpdatedHandler
import io.modularmonolith.modules.catalog.features.ProductPublishedHandler
import io.modularmonolith.modules.catalog.features.PublishProduct
import io.modularmonolith.modules.catalog.features.SeedDemoCatalog
import io.modularmonolith.modules.catalog.features.UpdateProductDetails
import io.modularmonolith.modules.catalog.features.UpdateProductPrice
import io.modularmonolith.modules.catalog.features.createCategory
import io.modularmonolith.modules.catalog.features.createProduct
import io.modularmonolith.modules.catalog.features.discontinueProduct
import io.modularmonolith.modules.catalog.features.getCategories
import io.modularmonolith.modules.catalog.features.getProductById
import io.modularmonolith.modules.catalog.features.publishProduct
import io.modularmonolith.modules.catalog.features.searchProducts
import io.modularmonolith.modules.catalog.features.updateProductDetails
import io.modularmonolith.modules.catalog.features.updateProductPrice

/** Categories and products: description, price and lifecycle. Stock belongs to Inventory. */
class CatalogModule(services: ModuleServices) : AppModule("Catalog", "catalog", services) {
    private val clock = services.clock
    private val db = CatalogDb(services.database, outbox)
    private val queries = CatalogQueries(services.database)
    private val createCategory = CreateCategory(db, clock)
    private val createProduct = CreateProduct(db, clock)

    /** For the modules that ask Catalog directly. */
    val publicApi: CatalogPublicApi = CatalogPublicQueries(services.database)

    init {
        domainEvents.on(ProductPublishedHandler(services.eventBus))
        domainEvents.on(ProductPriceUpdatedHandler(services.eventBus))
        domainEvents.on(ProductDiscontinuedHandler(services.eventBus))
    }

    override fun mapEndpoints(routes: ApiRoutes) = with(routes) {
        getCategories(queries)
        createCategory(createCategory)
        searchProducts(queries)
        getProductById(queries)
        createProduct(createProduct)
        publishProduct(PublishProduct(db, clock))
        updateProductDetails(UpdateProductDetails(db, clock))
        updateProductPrice(UpdateProductPrice(db, clock))
        discontinueProduct(DiscontinueProduct(db, clock))
    }

    suspend fun seedDemoCatalog() = SeedDemoCatalog(queries, createCategory, createProduct).handle()
}
