package io.modularmonolith.modules.catalog.features

import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.eventbus.EventBus
import io.modularmonolith.common.outbox.DomainEventHandler
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.toNoContent
import io.modularmonolith.modules.catalog.contracts.ProductDiscontinuedIntegrationEvent
import io.modularmonolith.modules.catalog.database.CatalogDb
import io.modularmonolith.modules.catalog.domain.ProductDiscontinuedDomainEvent
import kotlin.time.Clock
import kotlin.uuid.Uuid

class DiscontinueProduct(private val db: CatalogDb, private val clock: Clock) {
    suspend fun handle(productId: Uuid): Result<Unit> = db.changeProduct(productId) { it.discontinue(clock.now()) }
}

class ProductDiscontinuedHandler(private val bus: EventBus) : DomainEventHandler<ProductDiscontinuedDomainEvent> {
    override suspend fun handle(event: ProductDiscontinuedDomainEvent) =
        bus.publish(with(event) { ProductDiscontinuedIntegrationEvent(id, occurredOnUtc, productId, sku) })
}

fun ApiRoutes.discontinueProduct(useCase: DiscontinueProduct) =
    post("/api/catalog/products/{id}/discontinue", permission = "catalog:modify") {
        useCase.handle(uuid("id")).toNoContent()
    }
