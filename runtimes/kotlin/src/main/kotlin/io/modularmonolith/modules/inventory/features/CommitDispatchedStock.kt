package io.modularmonolith.modules.inventory.features

import io.modularmonolith.common.eventbus.IntegrationEventHandler
import io.modularmonolith.modules.inventory.database.InventoryDb
import io.modularmonolith.modules.inventory.domain.ReservationStatus
import io.modularmonolith.modules.shipments.contracts.ShipmentDispatchedIntegrationEvent
import kotlin.time.Clock
import kotlin.uuid.Uuid

/** Takes dispatched goods out of the stock on hand. */
class CommitDispatchedStock(private val db: InventoryDb, private val clock: Clock) {
    suspend fun handle(orderId: Uuid, shipmentNumber: String) = db.transaction {
        // The same lock as reserve and release, so a cancellation and a dispatch never interleave.
        db.lockId(orderId)
        val reservation = db.reservation(orderId) ?: return@transaction
        val wasReleased = reservation.status == ReservationStatus.Released
        val now = clock.now()
        if (!reservation.commit(now)) return@transaction
        val items = db.lockStockItems(reservation.lines.map { it.productId })
        val movements = reservation.lines.mapNotNull { line ->
            items[line.productId]?.let {
                if (wasReleased) {
                    it.dispatchReleased(line.quantity, shipmentNumber, now)
                } else {
                    it.commitDispatch(line.quantity, shipmentNumber, now)
                }
            }
        }
        db.save(items.values, movements)
        db.update(reservation)
    }
}

class ShipmentDispatchedHandler(private val useCase: CommitDispatchedStock) :
    IntegrationEventHandler<ShipmentDispatchedIntegrationEvent> {
    override suspend fun handle(event: ShipmentDispatchedIntegrationEvent) =
        useCase.handle(event.orderId, event.shipmentNumber)
}
