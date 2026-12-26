package io.modularmonolith.modules.catalog.features

import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.eventbus.EventBus
import io.modularmonolith.common.outbox.DomainEventHandler
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.toNoContent
import io.modularmonolith.modules.catalog.contracts.ProductPublishedIntegrationEvent
import io.modularmonolith.modules.catalog.database.CatalogDb
import io.modularmonolith.modules.catalog.domain.ProductPublishedDomainEvent
import kotlin.time.Clock
import kotlin.uuid.Uuid

class PublishProduct(private val db: CatalogDb, private val clock: Clock) {
    suspend fun handle(productId: Uuid): Result<Unit> = db.changeProduct(productId) { it.publish(clock.now()) }
}

/** Tells the other modules. The integration event keeps the domain event's id, so a repeat is recognised as one. */
class ProductPublishedHandler(private val bus: EventBus) : DomainEventHandler<ProductPublishedDomainEvent> {
    override suspend fun handle(event: ProductPublishedDomainEvent) = bus.publish(
        with(event) {
            ProductPublishedIntegrationEvent(id, occurredOnUtc, productId, sku, name, unitPrice, currency)
        },
    )
}

fun ApiRoutes.publishProduct(useCase: PublishProduct) =
    post("/api/catalog/products/{id}/publish", permission = "catalog:modify") {
        useCase.handle(uuid("id")).toNoContent()
    }
