package io.modularmonolith.modules.orders.features

import io.modularmonolith.modules.orders.database.OrdersDb
import io.modularmonolith.modules.orders.domain.Order
import kotlin.uuid.Uuid

/**
 * Applies what another module reported to the locked order, and saves it when [change] says that it applied. An event
 * about an unknown order, or one that comes too late to matter, is consumed without a write.
 */
internal suspend fun OrdersDb.applyToOrder(id: Uuid, change: (Order) -> Boolean) = transaction {
    val order = lockOrder(id)
    if (order != null && change(order)) update(order)
}
