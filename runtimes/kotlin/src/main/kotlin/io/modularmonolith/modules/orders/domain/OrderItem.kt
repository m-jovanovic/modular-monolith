package io.modularmonolith.modules.orders.domain

import io.modularmonolith.common.domain.Money
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

/** A product as the catalog described and priced it when the order was placed. */
@Serializable
data class OrderLine(
    val productId: Uuid,
    val sku: String,
    val productName: String,
    val quantity: Int,
    val unitPrice: Money,
)

class OrderItem(val id: Uuid, val line: OrderLine) {
    val lineTotal: Money = line.unitPrice * line.quantity
}
