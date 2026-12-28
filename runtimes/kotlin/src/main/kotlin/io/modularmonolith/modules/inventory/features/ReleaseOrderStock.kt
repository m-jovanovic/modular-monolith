package io.modularmonolith.modules.inventory.features

import io.modularmonolith.common.eventbus.IntegrationEventHandler
import io.modularmonolith.modules.inventory.database.InventoryDb
import io.modularmonolith.modules.inventory.domain.ReservationStatus
import io.modularmonolith.modules.shipments.contracts.OrderCancellationAcceptedIntegrationEvent
import kotlin.time.Clock
import kotlin.uuid.Uuid

/** Puts a cancelled order's units back on sale, once Shipments has accepted the cancellation. */
class ReleaseOrderStock(private val db: InventoryDb, private val clock: Clock) {
    suspend fun handle(orderId: Uuid, orderNumber: String) = db.transaction {
        db.lockId(orderId)
        // Recorded even without a reservation: order-placed may be handled after this event.
        db.recordCancellation(orderId)
        val reservation = db.reservation(orderId)
        if (reservation == null || reservation.status != ReservationStatus.Reserved) return@transaction
        val items = db.lockStockItems(reservation.lines.map { it.productId })
        val now = clock.now()
        reservation.release(now)
        val movements = reservation.lines.map { line ->
            items.getValue(line.productId).releaseReservation(line.quantity, orderNumber, now)
        }
        db.save(items.values, movements)
        db.update(reservation)
    }
}

class OrderCancellationAcceptedHandler(private val useCase: ReleaseOrderStock) :
    IntegrationEventHandler<OrderCancellationAcceptedIntegrationEvent> {
    override suspend fun handle(event: OrderCancellationAcceptedIntegrationEvent) =
        useCase.handle(event.orderId, event.orderNumber)
}
