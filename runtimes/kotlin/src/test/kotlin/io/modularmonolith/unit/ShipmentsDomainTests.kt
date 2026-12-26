package io.modularmonolith.unit

import io.modularmonolith.common.domain.Done
import io.modularmonolith.common.domain.newId
import io.modularmonolith.common.domain.randomTail
import io.modularmonolith.modules.shipments.domain.Destination
import io.modularmonolith.modules.shipments.domain.OrderCancellation
import io.modularmonolith.modules.shipments.domain.OrderCancellationAcceptedDomainEvent
import io.modularmonolith.modules.shipments.domain.Shipment
import io.modularmonolith.modules.shipments.domain.ShipmentDeliveredDomainEvent
import io.modularmonolith.modules.shipments.domain.ShipmentDispatchedDomainEvent
import io.modularmonolith.modules.shipments.domain.ShipmentErrors
import io.modularmonolith.modules.shipments.domain.ShipmentFulfilmentStartedDomainEvent
import io.modularmonolith.modules.shipments.domain.ShipmentStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class ShipmentsDomainTests {
    private val createdAt = Instant.parse("2026-12-03T12:00:00Z")
    private val later = createdAt + 5.minutes

    private fun shipmentIn(status: ShipmentStatus): Shipment = Shipment.forOrder(
        newId(), newId(), "ORD-1", Destination("Dock", "1 Main St", "Austin", "USA", "78701"), createdAt,
    ).apply {
        when (status) {
            ShipmentStatus.Pending -> Unit
            ShipmentStatus.Picking -> startPicking(createdAt)
            ShipmentStatus.Packed -> pack(createdAt)
            ShipmentStatus.Dispatched -> dispatch("DHL", "", createdAt)
            ShipmentStatus.Delivered -> {
                dispatch("DHL", "", createdAt)
                confirmDelivery(createdAt)
            }
            ShipmentStatus.Cancelled -> assertNotNull(OrderCancellation.decide(orderId, "ORD-1", this, createdAt))
        }
        takeDomainEvents()
        assertEquals(status, this.status)
    }

    @Test
    fun `a new shipment is pending and numbered after its id`() {
        val shipment = shipmentIn(ShipmentStatus.Pending)
        assertEquals("SHP-20261203-${shipment.id.randomTail()}", shipment.shipmentNumber)
        assertNull(shipment.carrier)
    }

    @Test
    fun `each step is refused from a status it cannot follow`() {
        val started = setOf(ShipmentStatus.Pending, ShipmentStatus.Picking)
        val steps = listOf(
            Triple("start-picking", setOf(ShipmentStatus.Pending)) { s: Shipment -> s.startPicking(later) },
            Triple("mark-packed", started) { s: Shipment -> s.pack(later) },
            Triple("dispatch", started + ShipmentStatus.Packed) { s: Shipment -> s.dispatch("DHL", "", later) },
            Triple("confirm-delivery", setOf(ShipmentStatus.Dispatched)) { s: Shipment -> s.confirmDelivery(later) },
        )
        for ((action, allowed, step) in steps) {
            for (status in ShipmentStatus.entries) {
                val shipment = shipmentIn(status)
                val expected = if (status in allowed) Done else ShipmentErrors.invalidTransition(status, action)
                assertEquals(expected, step(shipment), "$action from $status")
                if (status !in allowed) {
                    assertEquals(status, shipment.status)
                    assertEquals(emptyList(), shipment.takeDomainEvents())
                }
            }
        }
    }

    @Test
    fun `leaving Pending raises the start of fulfilment exactly once`() {
        val stepByStep = shipmentIn(ShipmentStatus.Pending)
        stepByStep.startPicking(later)
        val started = assertIs<ShipmentFulfilmentStartedDomainEvent>(stepByStep.takeDomainEvents().single())
        assertEquals(stepByStep.orderId, started.orderId)
        assertEquals(stepByStep.shipmentNumber, started.shipmentNumber)
        stepByStep.pack(later)
        assertEquals(emptyList(), stepByStep.takeDomainEvents())
        stepByStep.dispatch("DHL", "", later)
        assertIs<ShipmentDispatchedDomainEvent>(stepByStep.takeDomainEvents().single())

        val packedAtOnce = shipmentIn(ShipmentStatus.Pending)
        packedAtOnce.pack(later)
        assertIs<ShipmentFulfilmentStartedDomainEvent>(packedAtOnce.takeDomainEvents().single())

        val dispatchedAtOnce = shipmentIn(ShipmentStatus.Pending)
        dispatchedAtOnce.dispatch("DHL", "", later)
        val events = dispatchedAtOnce.takeDomainEvents()
        assertIs<ShipmentFulfilmentStartedDomainEvent>(events[0])
        assertIs<ShipmentDispatchedDomainEvent>(events[1])
        assertEquals(2, events.size)
    }

    @Test
    fun `dispatch cleans the tracking code or makes one`() {
        val given = shipmentIn(ShipmentStatus.Packed)
        given.dispatch(" DHL ", " ab-12 ", later)
        assertEquals("DHL" to "AB-12", given.carrier to given.trackingCode)
        assertEquals(later, given.dispatchedAtUtc)

        val made = shipmentIn(ShipmentStatus.Packed)
        made.dispatch("DHL", " ", later)
        assertEquals("TRK-${made.id.randomTail()}", made.trackingCode)
        val event = assertIs<ShipmentDispatchedDomainEvent>(made.takeDomainEvents().single())
        assertEquals(made.trackingCode, event.trackingCode)
    }

    @Test
    fun `delivery records its time`() {
        val shipment = shipmentIn(ShipmentStatus.Dispatched)
        shipment.confirmDelivery(later)
        assertEquals(later, shipment.deliveredAtUtc)
        val event = assertIs<ShipmentDeliveredDomainEvent>(shipment.takeDomainEvents().single())
        assertEquals(later, event.deliveredAtUtc)
    }

    @Test
    fun `a cancellation is accepted until the warehouse starts`() {
        val pending = shipmentIn(ShipmentStatus.Pending)
        for (shipment in listOf(pending, null)) {
            val orderId = shipment?.orderId ?: newId()
            val accepted = assertNotNull(OrderCancellation.decide(orderId, "ORD-1", shipment, later))
            assertEquals(orderId, accepted.orderId)
            val event = assertIs<OrderCancellationAcceptedDomainEvent>(accepted.takeDomainEvents().single())
            assertEquals(orderId to "ORD-1", event.orderId to event.orderNumber)
        }
        assertEquals(ShipmentStatus.Cancelled, pending.status)
        assertEquals(later, pending.updatedAtUtc)
        assertNotNull(OrderCancellation.decide(pending.orderId, "ORD-1", pending, later), "already cancelled is fine")

        for (status in listOf(
            ShipmentStatus.Picking, ShipmentStatus.Packed, ShipmentStatus.Dispatched, ShipmentStatus.Delivered,
        )) {
            val shipment = shipmentIn(status)
            assertNull(OrderCancellation.decide(shipment.orderId, "ORD-1", shipment, later))
            assertEquals(status, shipment.status)
        }
    }
}
