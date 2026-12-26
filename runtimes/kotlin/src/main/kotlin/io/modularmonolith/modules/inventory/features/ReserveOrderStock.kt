package io.modularmonolith.modules.inventory.features

import io.modularmonolith.common.domain.getOrElse
import io.modularmonolith.common.eventbus.EventBus
import io.modularmonolith.common.eventbus.IntegrationEventHandler
import io.modularmonolith.common.outbox.DomainEventHandler
import io.modularmonolith.modules.inventory.contracts.OrderStockRejectedIntegrationEvent
import io.modularmonolith.modules.inventory.contracts.OrderStockReservedIntegrationEvent
import io.modularmonolith.modules.inventory.contracts.ReservedOrderLineContract
import io.modularmonolith.modules.inventory.database.InventoryDb
import io.modularmonolith.modules.inventory.domain.OrderStockRejectedDomainEvent
import io.modularmonolith.modules.inventory.domain.OrderStockReservedDomainEvent
import io.modularmonolith.modules.inventory.domain.ReservedLineSnapshot
import io.modularmonolith.modules.inventory.domain.ShippingAddress
import io.modularmonolith.modules.inventory.domain.StockItem
import io.modularmonolith.modules.inventory.domain.StockReservation
import io.modularmonolith.modules.orders.contracts.OrderPlacedIntegrationEvent
import kotlin.time.Clock
import kotlin.uuid.Uuid

/** Reserves every line of a placed order or none of them, and says which through an event. */
class ReserveOrderStock(private val db: InventoryDb, private val clock: Clock) {
    suspend fun handle(order: OrderPlacedIntegrationEvent) = db.transaction {
        db.lockId(order.orderId)
        // Cancelled before it was reserved, or a redelivery. Asked after the lock, so the answer is current.
        if (db.wasCancelledOrReserved(order.orderId)) return@transaction
        val items = db.lockStockItems(order.items.map { it.productId })
        val shortages = shortages(order, items)
        if (shortages.isEmpty()) {
            reserve(order, items)
        } else {
            db.insert(
                StockReservation.rejected(
                    order.orderId, order.orderNumber, order.recipientName, shortages, clock.now(),
                ),
            )
        }
    }

    private fun shortages(order: OrderPlacedIntegrationEvent, items: Map<Uuid, StockItem>): List<String> =
        order.items.mapNotNull { line ->
            val item = items[line.productId]
            when {
                item == null -> "SKU '${line.sku}' has not been provisioned in warehouse inventory."
                item.availableQuantity < line.quantity ->
                    "SKU '${line.sku}' requested ${line.quantity} but only ${item.availableQuantity} available."
                else -> null
            }
        }

    private suspend fun reserve(order: OrderPlacedIntegrationEvent, items: Map<Uuid, StockItem>) {
        val now = clock.now()
        val lines = mutableListOf<ReservedLineSnapshot>()
        val movements = order.items.map { line ->
            val item = items.getValue(line.productId)
            lines += ReservedLineSnapshot(line.productId, item.sku, line.productName, line.quantity)
            // Throws, so that nothing of a half reserved order commits.
            item.reserve(line.quantity, order.orderNumber, now).getOrElse { error(it.description) }
        }
        db.save(items.values, movements)
        val address = ShippingAddress(
            order.shippingStreet, order.shippingCity, order.shippingCountry, order.shippingPostalCode,
        )
        db.insert(
            StockReservation.reserved(
                order.orderId, order.customerId, order.orderNumber, order.recipientName, address, lines, now,
            ),
        )
    }
}

class OrderPlacedHandler(private val useCase: ReserveOrderStock) :
    IntegrationEventHandler<OrderPlacedIntegrationEvent> {
    override suspend fun handle(event: OrderPlacedIntegrationEvent) = useCase.handle(event)
}

class OrderStockReservedHandler(private val bus: EventBus) : DomainEventHandler<OrderStockReservedDomainEvent> {
    override suspend fun handle(event: OrderStockReservedDomainEvent) = bus.publish(
        with(event) {
            OrderStockReservedIntegrationEvent(
                id, occurredOnUtc, orderId, customerId, orderNumber, recipientName, shippingStreet, shippingCity,
                shippingCountry, shippingPostalCode,
                reservedItems.map { ReservedOrderLineContract(it.productId, it.sku, it.productName, it.quantity) },
            )
        },
    )
}

class OrderStockRejectedHandler(private val bus: EventBus) : DomainEventHandler<OrderStockRejectedDomainEvent> {
    override suspend fun handle(event: OrderStockRejectedDomainEvent) = bus.publish(
        with(event) { OrderStockRejectedIntegrationEvent(id, occurredOnUtc, orderId, orderNumber, reason) },
    )
}
