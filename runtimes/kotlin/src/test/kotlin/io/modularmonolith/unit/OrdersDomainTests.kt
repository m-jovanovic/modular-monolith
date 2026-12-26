package io.modularmonolith.unit

import io.modularmonolith.common.domain.Done
import io.modularmonolith.common.domain.Money
import io.modularmonolith.common.domain.Ok
import io.modularmonolith.common.domain.documentNumber
import io.modularmonolith.common.domain.newId
import io.modularmonolith.modules.orders.domain.Customer
import io.modularmonolith.modules.orders.domain.Order
import io.modularmonolith.modules.orders.domain.OrderCancelledDomainEvent
import io.modularmonolith.modules.orders.domain.OrderErrors
import io.modularmonolith.modules.orders.domain.OrderLine
import io.modularmonolith.modules.orders.domain.OrderPlacedDomainEvent
import io.modularmonolith.modules.orders.domain.OrderStatus
import io.modularmonolith.modules.orders.domain.ShippingAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.uuid.Uuid

class OrdersDomainTests {
    private val placedAt = Instant.parse("2026-12-03T23:30:00Z")
    private val later = placedAt + 5.minutes
    private val customer = Customer.fromProfile(newId(), " Ada@Example.com ", " Ada ", " Lovelace ", placedAt, placedAt)
    private val address = ShippingAddress(" 1 Main St ", " Austin ", " USA ", " 78701 ")

    private fun line(quantity: Int, price: String) = OrderLine(newId(), "SKU-1", "Blade", quantity, Money.of(price))

    private fun place(vararg lines: OrderLine, recipientName: String = "") =
        Order.place(customer, recipientName, address, " usd ", lines.asList(), "key", placedAt)

    private fun newOrder(): Order =
        assertIs<Ok<Order.Placed>>(place(line(1, "10.00"))).value.order.also { it.takeDomainEvents() }

    private fun orderIn(status: OrderStatus): Order = newOrder().apply {
        when (status) {
            OrderStatus.PendingStock -> Unit
            OrderStatus.Confirmed -> confirmStock(placedAt)
            OrderStatus.Shipped -> markShipped("UPS", "FIRST", placedAt)
            OrderStatus.Delivered -> markDelivered(placedAt)
            OrderStatus.StockRejected -> rejectStock("none left", placedAt)
            OrderStatus.CancellationPending -> cancel("changed my mind", placedAt)
            OrderStatus.Cancelled -> {
                cancel("changed my mind", placedAt)
                confirmCancellation(placedAt)
            }
        }
        takeDomainEvents()
        assertEquals(status, this.status)
    }

    /** Applies [change] to an order in every status and returns the statuses in which it did something. */
    private fun appliesIn(change: Order.() -> Boolean): Set<OrderStatus> = OrderStatus.entries.filterTo(mutableSetOf()) {
        val order = orderIn(it)
        val applied = order.change()
        assertEquals(if (applied) later else placedAt, order.updatedAtUtc)
        if (!applied) assertEquals(it, order.status)
        applied
    }

    @Test
    fun `placing an order takes a snapshot and raises one event`() {
        val lines = arrayOf(line(3, "2.68"), line(1, "0.01"))
        val placed = assertIs<Ok<Order.Placed>>(place(*lines, recipientName = " Loading Dock ")).value
        val order = placed.order
        assertEquals(OrderStatus.PendingStock, order.status)
        assertEquals(Money.of("8.05"), order.totalAmount)
        assertEquals(listOf(Money.of("8.04"), Money.of("0.01")), placed.items.map { it.lineTotal })
        assertEquals("Ada Lovelace", order.customerName)
        assertEquals("ada@example.com", order.customerEmail)
        assertEquals("USD", order.currency)
        assertEquals(ShippingAddress("1 Main St", "Austin", "USA", "78701"), order.address)
        assertEquals("ORD-20261203-" + order.id.toHexString().takeLast(12).uppercase(), order.orderNumber)

        val event = assertIs<OrderPlacedDomainEvent>(order.takeDomainEvents().single())
        assertEquals("Loading Dock", event.recipientName)
        assertEquals("Ada Lovelace", event.customerName)
        assertEquals(lines.asList(), event.items)
        assertEquals(placedAt, event.occurredOnUtc)
        assertEquals(emptyList(), order.takeDomainEvents())
    }

    @Test
    fun `a blank recipient means the customer`() {
        val order = assertIs<Ok<Order.Placed>>(place(line(1, "1.00"), recipientName = "  ")).value.order
        assertEquals("Ada Lovelace", assertIs<OrderPlacedDomainEvent>(order.takeDomainEvents().single()).recipientName)
    }

    @Test
    fun `an order without lines or beyond the money columns is refused`() {
        assertEquals(OrderErrors.emptyOrder, place())
        assertEquals(OrderErrors.amountTooLarge, place(line(2, "9999999999999999.99")))
        assertEquals(OrderErrors.amountTooLarge, place(line(1, "9999999999999999.99"), line(1, "0.01")))
        assertIs<Ok<Order.Placed>>(place(line(1, "9999999999999999.99")))
    }

    @Test
    fun `each event only applies in the statuses it can follow`() {
        val open = setOf(OrderStatus.PendingStock, OrderStatus.Confirmed, OrderStatus.CancellationPending)
        assertEquals(setOf(OrderStatus.PendingStock), appliesIn { confirmStock(later) })
        assertEquals(setOf(OrderStatus.PendingStock), appliesIn { rejectStock("none", later) })
        assertEquals(setOf(OrderStatus.CancellationPending), appliesIn { confirmCancellation(later) })
        assertEquals(open, appliesIn { markFulfilmentStarted(later) })
        // Delivered: the dispatch was handled last, and the order still lacks its carrier.
        assertEquals(open + OrderStatus.Delivered, appliesIn { markShipped("DHL", "T-1", later) })
        assertEquals(open + OrderStatus.Shipped, appliesIn { markDelivered(later) })
    }

    @Test
    fun `cancelling waits for Shipments and raises its event once`() {
        for (status in listOf(OrderStatus.PendingStock, OrderStatus.Confirmed)) {
            val order = orderIn(status)
            assertEquals(Done, order.cancel("  too slow ", later))
            assertEquals(OrderStatus.CancellationPending, order.status)
            assertEquals("too slow", order.cancellationReason)
            val event = assertIs<OrderCancelledDomainEvent>(order.takeDomainEvents().single())
            assertEquals("too slow", event.reason)
            assertEquals(order.orderNumber, event.orderNumber)

            assertEquals(Done, order.cancel("again", later))
            assertEquals("too slow", order.cancellationReason)
            assertEquals(emptyList(), order.takeDomainEvents())
            assertTrue(order.confirmCancellation(later))
            assertEquals(OrderStatus.Cancelled, order.status)
            assertEquals("too slow", order.cancellationReason)
        }
    }

    @Test
    fun `a blank reason gets a default`() {
        val order = newOrder()
        assertEquals(Done, order.cancel(" ", later))
        assertEquals("Customer requested cancellation", order.cancellationReason)
    }

    @Test
    fun `an order that has ended or left cannot be cancelled`() {
        for (status in listOf(
            OrderStatus.Shipped, OrderStatus.Delivered, OrderStatus.StockRejected, OrderStatus.Cancelled,
        )) {
            assertEquals(OrderErrors.cannotCancel(status), orderIn(status).cancel("late", later))
        }
    }

    @Test
    fun `fulfilment ends the time to cancel, also before the stock event`() {
        val order = orderIn(OrderStatus.PendingStock)
        assertTrue(order.markFulfilmentStarted(later))
        assertEquals(OrderStatus.PendingStock, order.status)
        assertEquals(later, order.fulfilmentStartedAtUtc)
        assertEquals(OrderErrors.fulfilmentStarted, order.cancel("late", later))
        assertFalse(order.markFulfilmentStarted(later + 1.minutes))
        assertTrue(order.confirmStock(later))
        assertEquals(OrderStatus.Confirmed, order.status)
    }

    @Test
    fun `a refused cancellation puts the order back on its way`() {
        val restored = orderIn(OrderStatus.CancellationPending)
        assertTrue(restored.markFulfilmentStarted(later))
        assertEquals(OrderStatus.Confirmed, restored.status)
        assertNull(restored.cancellationReason)
        assertFalse(restored.confirmCancellation(later))

        val shipped = orderIn(OrderStatus.CancellationPending)
        assertTrue(shipped.markShipped("DHL", "T-1", later))
        assertEquals(OrderStatus.Shipped, shipped.status)
        assertNull(shipped.cancellationReason)

        val delivered = orderIn(OrderStatus.CancellationPending)
        assertTrue(delivered.markDelivered(later))
        assertEquals(OrderStatus.Delivered, delivered.status)
        assertNull(delivered.cancellationReason)
    }

    @Test
    fun `a dispatch handled after the delivery only adds the carrier`() {
        val order = orderIn(OrderStatus.Delivered)
        assertTrue(order.markShipped("DHL", "T-1", later))
        assertEquals(OrderStatus.Delivered, order.status)
        assertEquals("DHL" to "T-1", order.carrier to order.trackingCode)
        assertFalse(order.markShipped("UPS", "T-2", later))
        assertEquals("DHL", order.carrier)
    }

    @Test
    fun `a fallback customer is named after the recipient or the email`() {
        fun name(recipient: String) = Customer.fallback(newId(), "Grace.Hopper@example.com", recipient, placedAt)
        assertEquals("Navy Yard", name(" Navy Yard ").fullName)
        assertEquals("Grace.Hopper", name(" ").fullName)
        assertNull(name("").profileUpdatedAtUtc)
        assertEquals("grace.hopper@example.com", name("").email)
        val emoji = "\uD83D\uDE80"
        assertEquals(emoji.repeat(100), name(emoji.repeat(150)).firstName, "a surrogate pair is one character")
    }

    @Test
    fun `a document number takes its date in UTC and the random end of the id`() {
        val id = Uuid.parse("019b0000-0000-7000-8000-abcdef012345")
        assertEquals("ORD-20261203-ABCDEF012345", documentNumber("ORD", id, placedAt))
    }
}
