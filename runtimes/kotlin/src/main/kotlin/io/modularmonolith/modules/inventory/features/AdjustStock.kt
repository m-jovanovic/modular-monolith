package io.modularmonolith.modules.inventory.features

import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.maxLength
import io.modularmonolith.common.domain.notBlank
import io.modularmonolith.common.domain.notEmpty
import io.modularmonolith.common.domain.validate
import io.modularmonolith.common.eventbus.EventBus
import io.modularmonolith.common.outbox.DomainEventHandler
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.toNoContent
import io.modularmonolith.modules.inventory.contracts.LowStockDetectedIntegrationEvent
import io.modularmonolith.modules.inventory.database.InventoryDb
import io.modularmonolith.modules.inventory.domain.LowStockDetectedDomainEvent
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.uuid.Uuid

class AdjustStock(private val db: InventoryDb, private val clock: Clock) {
    @Serializable
    data class Command(val quantityDelta: Int = 0, val reorderThreshold: Int? = null, val reason: String = "")

    suspend fun handle(productId: Uuid, command: Command): Result<Unit> {
        validate {
            field("ProductId", productId).notEmpty()
            field("Reason", command.reason).notBlank().maxLength(250)
        }?.let { return it }
        return db.changeStock(productId) {
            it.adjust(command.quantityDelta, command.reorderThreshold, command.reason, clock.now())
        }
    }
}

class LowStockDetectedHandler(private val bus: EventBus) : DomainEventHandler<LowStockDetectedDomainEvent> {
    override suspend fun handle(event: LowStockDetectedDomainEvent) = bus.publish(
        with(event) {
            LowStockDetectedIntegrationEvent(
                id, occurredOnUtc, productId, sku, productName, availableQuantity, reorderThreshold,
            )
        },
    )
}

fun ApiRoutes.adjustStock(useCase: AdjustStock) =
    put("/api/inventory/stock/{productId}/adjust", permission = "inventory:modify") {
        useCase.handle(uuid("productId"), body()).toNoContent()
    }
