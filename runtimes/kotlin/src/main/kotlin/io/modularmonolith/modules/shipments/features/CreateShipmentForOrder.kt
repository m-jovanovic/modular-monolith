package io.modularmonolith.modules.shipments.features

import io.modularmonolith.common.domain.newId
import io.modularmonolith.common.eventbus.IntegrationEventHandler
import io.modularmonolith.modules.inventory.contracts.OrderStockReservedIntegrationEvent
import io.modularmonolith.modules.shipments.database.ShipmentsDb
import io.modularmonolith.modules.shipments.domain.Destination
import io.modularmonolith.modules.shipments.domain.Shipment
import io.modularmonolith.modules.shipments.domain.ShipmentItem
import kotlin.time.Clock

/** The stock is reserved, so the warehouse gets a shipment to pick, unless the order was cancelled before. */
class CreateShipmentForOrder(private val db: ShipmentsDb, private val clock: Clock) :
    IntegrationEventHandler<OrderStockReservedIntegrationEvent> {
    override suspend fun handle(event: OrderStockReservedIntegrationEvent) = db.transaction {
        db.lockOrder(event.orderId)
        if (!db.isOrderSettled(event.orderId)) create(event)
    }

    private suspend fun create(event: OrderStockReservedIntegrationEvent) = with(event) {
        val destination =
            Destination(recipientName, shippingStreet, shippingCity, shippingCountry, shippingPostalCode)
        db.insert(
            Shipment.forOrder(orderId, customerId, orderNumber, destination, clock.now()),
            reservedItems.map { ShipmentItem(newId(), it.productId, it.sku, it.productName, it.quantity) },
        )
    }
}
