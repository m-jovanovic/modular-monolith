package io.modularmonolith.modules.inventory.domain

import io.modularmonolith.common.domain.newId
import kotlin.time.Instant
import kotlin.uuid.Uuid

enum class StockMovementType { InitialStock, Restock, Adjustment, Reserved, Released, Dispatched }

/** One line of the stock ledger. It is written once and never changes. */
data class StockMovement(
    val stockItemId: Uuid,
    val productId: Uuid,
    val sku: String,
    val movementType: StockMovementType,
    val quantityDelta: Int,
    val reference: String,
    val occurredAtUtc: Instant,
    val id: Uuid = newId(),
)
