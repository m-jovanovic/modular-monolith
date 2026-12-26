package io.modularmonolith.unit

import io.modularmonolith.common.domain.DomainError
import io.modularmonolith.common.domain.Ok
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.newId
import io.modularmonolith.modules.inventory.domain.InventoryErrors
import io.modularmonolith.modules.inventory.domain.LowStockDetectedDomainEvent
import io.modularmonolith.modules.inventory.domain.OrderStockRejectedDomainEvent
import io.modularmonolith.modules.inventory.domain.OrderStockReservedDomainEvent
import io.modularmonolith.modules.inventory.domain.PurchaseOrder
import io.modularmonolith.modules.inventory.domain.PurchaseOrderErrors
import io.modularmonolith.modules.inventory.domain.PurchaseOrderStatus
import io.modularmonolith.modules.inventory.domain.ReservationStatus
import io.modularmonolith.modules.inventory.domain.ReservedLineSnapshot
import io.modularmonolith.modules.inventory.domain.ShippingAddress
import io.modularmonolith.modules.inventory.domain.StockItem
import io.modularmonolith.modules.inventory.domain.StockMovement
import io.modularmonolith.modules.inventory.domain.StockMovementType
import io.modularmonolith.modules.inventory.domain.StockReservation
import io.modularmonolith.modules.inventory.features.DemoOpeningStock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

class InventoryDomainTests {
    private val now = Clock.System.now()

    private fun item(onHand: Int = 10, reorder: Int = 3) =
        StockItem.provision(newId(), " sku-1 ", " Widget ", onHand, reorder, now)

    private fun <T> Result<T>.value(): T = assertIs<Ok<T>>(this).value

    private fun Result<*>.code() = assertIs<DomainError>(this).code

    @Test
    fun `provisioning normalises the SKU and records opening stock only when there is some`() {
        val stocked = item()
        assertEquals("SKU-1", stocked.sku)
        assertEquals("Widget", stocked.productName)
        assertEquals(StockMovementType.InitialStock, stocked.openingMovement()?.movementType)
        assertEquals(10, stocked.openingMovement()?.quantityDelta)
        val empty = item(onHand = -5, reorder = -1)
        assertEquals(0, empty.quantityOnHand)
        assertEquals(0, empty.reorderThreshold)
        assertNull(empty.openingMovement())
    }

    @Test
    fun `restock adds units and refuses bad, discontinued or overflowing ones`() {
        val item = item()
        assertEquals("Manual warehouse restock", item.restock(5, "  ", now).value().reference)
        assertEquals("PO 1", item.restock(1, " PO 1 ", now).value().reference)
        assertEquals(16, item.quantityOnHand)
        assertEquals(InventoryErrors.invalidQuantity.code, item.restock(0, "", now).code())
        assertEquals(InventoryErrors.stockCapacityExceeded.code, item.restock(Int.MAX_VALUE, "", now).code())
        item.markDiscontinued(now)
        assertEquals("Inventory.DiscontinuedProduct", item.restock(1, "", now).code())
        assertEquals(16, item.quantityOnHand)
    }

    @Test
    fun `adjust never takes reserved units and clamps the threshold`() {
        val item = item()
        item.reserve(4, "O-1", now)
        item.takeDomainEvents()
        assertEquals("Inventory.NegativeOnHand", item.adjust(-7, null, "count", now).code())
        assertEquals("Inventory.StockCapacityExceeded", item.adjust(Int.MAX_VALUE, null, "count", now).code())
        assertEquals("Inventory cycle count adjustment", item.adjust(-6, -2, " ", now).value().reference)
        assertEquals(4, item.quantityOnHand)
        assertEquals(0, item.reorderThreshold)
        val event = assertIs<LowStockDetectedDomainEvent>(item.takeDomainEvents().single())
        assertEquals(0, event.availableQuantity)
        assertEquals("count", item.adjust(1, null, " count ", now).value().reference)
        assertEquals(0, item.reorderThreshold)
        assertTrue(item.takeDomainEvents().isEmpty())
    }

    @Test
    fun `reserve raises low stock only at the threshold and for products still sold`() {
        val item = item()
        assertEquals("Inventory.InvalidQuantity", item.reserve(0, "O", now).code())
        assertEquals("Inventory.InsufficientStock", item.reserve(11, "O", now).code())
        val movement: StockMovement = item.reserve(2, "O", now).value()
        assertEquals(-2, movement.quantityDelta)
        assertEquals("Reserved for order O", movement.reference)
        assertTrue(item.takeDomainEvents().isEmpty())
        item.reserve(5, "O", now)
        assertEquals(1, item.takeDomainEvents().size)
        item.markDiscontinued(now)
        item.reserve(1, "O", now)
        assertTrue(item.takeDomainEvents().isEmpty())
    }

    @Test
    fun `release and dispatch never go below zero`() {
        val item = item()
        item.reserve(4, "O", now)
        assertEquals(4, item.releaseReservation(9, "O", now).quantityDelta)
        assertEquals(0, item.quantityReserved)
        item.reserve(4, "O", now)
        val dispatched = item.commitDispatch(9, "S-1", now)
        assertEquals(-4, dispatched.quantityDelta)
        assertEquals("Dispatched in shipment S-1", dispatched.reference)
        assertEquals(6, item.quantityOnHand)
        val late = item.dispatchReleased(50, "S-2", now)
        assertEquals(-6, late.quantityDelta)
        assertEquals("Dispatched in shipment S-2 after its order was cancelled", late.reference)
        assertEquals(0, item.quantityOnHand)
    }

    @Test
    fun `a reservation moves only forward`() {
        val lines = listOf(ReservedLineSnapshot(newId(), "A", "A", 1))
        val reserved = StockReservation.reserved(newId(), newId(), "O", "R", ShippingAddress.NONE, lines, now)
        assertIs<OrderStockReservedDomainEvent>(reserved.takeDomainEvents().single())
        assertTrue(reserved.release(now))
        assertFalse(reserved.release(now))
        assertTrue(reserved.commit(now))
        assertFalse(reserved.commit(now))
        assertEquals(ReservationStatus.Committed, reserved.status)

        val rejected = StockReservation.rejected(newId(), "O", "R", listOf("short."), now)
        assertEquals("short.", rejected.rejectionReason)
        assertIs<OrderStockRejectedDomainEvent>(rejected.takeDomainEvents().single())
        assertFalse(rejected.commit(now))
        assertFalse(rejected.release(now))
    }

    @Test
    fun `a long rejection reason keeps whole sentences and counts the rest`() {
        val sentence = "x".repeat(98) + "."
        val reason = StockReservation.describeShortages(List(30) { sentence })
        assertTrue(reason.length <= StockReservation.MAX_REJECTION_REASON_LENGTH)
        assertTrue(reason.endsWith("more lines cannot be reserved."))
        assertTrue(
            StockReservation.describeShortages(listOf("short.", "y".repeat(2000)))
                .endsWith("short. 1 more line cannot be reserved."),
        )
        assertEquals("1 more line cannot be reserved.", StockReservation.describeShortages(listOf("z".repeat(2000))))
    }

    @Test
    fun `a purchase order is received in parts and closes`() {
        val order = PurchaseOrder.open(newId(), "  Northline ", 5, now)
        assertEquals("Northline", order.supplier)
        order.receive(2, now).value()
        assertEquals(PurchaseOrderStatus.PartiallyReceived, order.status)
        assertEquals(PurchaseOrderErrors.overReceipt, order.receive(4, now))
        order.receive(3, now).value()
        assertEquals(PurchaseOrderStatus.Received, order.status)
        assertEquals(PurchaseOrderErrors.closed, order.receive(1, now))
        assertEquals(PurchaseOrderErrors.closed, order.cancel(now))
    }

    @Test
    fun `cancelling a purchase order twice changes nothing and closes it`() {
        val order = PurchaseOrder.open(newId(), "N", 5, now)
        order.cancel(now).value()
        val cancelledAt = order.updatedAtUtc
        order.cancel(Clock.System.now()).value()
        assertEquals(cancelledAt, order.updatedAtUtc)
        assertEquals(PurchaseOrderErrors.closed, order.receive(1, now))
    }

    @Test
    fun `demo opening stock applies only once enabled`() {
        val opening = DemoOpeningStock()
        assertEquals(DemoOpeningStock.Level(0, 0), opening.levelFor("GPU-MOD-H200"))
        opening.enable()
        assertEquals(DemoOpeningStock.Level(2, 3), opening.levelFor(" gpu-mod-h200 "))
        assertEquals(DemoOpeningStock.Level(0, 0), opening.levelFor("OTHER"))
    }
}
