package io.modularmonolith.modules.catalog.features

import io.modularmonolith.common.domain.Money
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.price
import io.modularmonolith.common.domain.validate
import io.modularmonolith.common.eventbus.EventBus
import io.modularmonolith.common.outbox.DomainEventHandler
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.toNoContent
import io.modularmonolith.modules.catalog.contracts.ProductPriceUpdatedIntegrationEvent
import io.modularmonolith.modules.catalog.database.CatalogDb
import io.modularmonolith.modules.catalog.domain.ProductPriceUpdatedDomainEvent
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.uuid.Uuid

class UpdateProductPrice(private val db: CatalogDb, private val clock: Clock) {
    @Serializable
    data class Command(val unitPrice: Money = Money.ZERO)

    suspend fun handle(productId: Uuid, command: Command): Result<Unit> {
        validate { field("UnitPrice", command.unitPrice).price() }?.let { return it }
        return db.changeProduct(productId) { it.updatePrice(command.unitPrice, clock.now()) }
    }
}

class ProductPriceUpdatedHandler(private val bus: EventBus) : DomainEventHandler<ProductPriceUpdatedDomainEvent> {
    override suspend fun handle(event: ProductPriceUpdatedDomainEvent) = bus.publish(
        with(event) {
            ProductPriceUpdatedIntegrationEvent(
                id, occurredOnUtc, productId, sku, previousUnitPrice, newUnitPrice, currency,
            )
        },
    )
}

fun ApiRoutes.updateProductPrice(useCase: UpdateProductPrice) =
    put("/api/catalog/products/{id}/price", permission = "catalog:modify") {
        useCase.handle(uuid("id"), body()).toNoContent()
    }
