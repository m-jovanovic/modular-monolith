package io.modularmonolith.integration

import io.modularmonolith.common.domain.newId
import io.modularmonolith.modules.shipments.contracts.OrderCancellationAcceptedIntegrationEvent
import io.modularmonolith.modules.shipments.contracts.ShipmentDeliveredIntegrationEvent
import io.modularmonolith.modules.shipments.contracts.ShipmentDispatchedIntegrationEvent
import io.modularmonolith.modules.shipments.contracts.ShipmentFulfilmentStartedIntegrationEvent
import io.modularmonolith.modules.users.contracts.UserProfileUpdatedIntegrationEvent
import io.modularmonolith.modules.users.contracts.UserRegisteredIntegrationEvent
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** What the Orders module does with the events of the others, in whatever order they arrive. */
@NeedsPostgres
class OrdersEventTests {
    private val host = OrderingHost()
    private val now = Clock.System.now()

    @AfterTest
    fun close() = host.close()

    private fun started(orderId: Uuid) = ShipmentFulfilmentStartedIntegrationEvent(newId(), now, newId(), "SHP-1", orderId)

    private fun dispatched(orderId: Uuid, carrier: String = "DHL") =
        ShipmentDispatchedIntegrationEvent(newId(), now, newId(), "SHP-1", orderId, carrier, "T-1")

    private fun delivered(orderId: Uuid) =
        ShipmentDeliveredIntegrationEvent(newId(), now, newId(), "SHP-1", orderId, now)

    private fun accepted(orderId: Uuid) = OrderCancellationAcceptedIntegrationEvent(newId(), now, orderId, "ORD-1")

    private suspend fun newOrder(): Uuid = host.placeOrder(host.product("10.00")).also { host.settle() }

    private suspend fun cancel(id: Uuid) = host.send("POST", "/api/orders/$id/cancel", host.buyer)

    private suspend fun status(id: Uuid) = host.order(id).text("status")

    private suspend fun customerNames(id: Uuid) = host.database.query(
        "SELECT email, first_name, last_name FROM orders.customers WHERE id = ?", id,
    ) { "${it.string("email")} ${it.string("first_name")} ${it.string("last_name")}" }

    @Test
    fun `the newest profile wins whichever event is handled first`() = runBlocking {
        fun registered(id: Uuid, at: Instant) =
            UserRegisteredIntegrationEvent(newId(), at, id, "Ada@Example.com", "Ada", "Byron")
        fun updated(id: Uuid, at: Instant, lastName: String) =
            UserProfileUpdatedIntegrationEvent(newId(), at, id, "ada@example.com", "Ada", lastName)

        val inOrder = newId()
        host.publish(registered(inOrder, now))
        assertEquals(listOf("ada@example.com Ada Byron"), customerNames(inOrder))
        host.publish(updated(inOrder, now + 1.minutes, "Lovelace"))
        assertEquals(listOf("ada@example.com Ada Lovelace"), customerNames(inOrder))

        val reversed = newId()
        host.publish(updated(reversed, now + 2.minutes, "King"))
        host.publish(updated(reversed, now + 1.minutes, "Lovelace"))
        host.publish(registered(reversed, now))
        assertEquals(listOf("ada@example.com Ada King"), customerNames(reversed))
    }

    @Test
    fun `a profile replaces the fallback customer and names the next order`() = runBlocking {
        val first = newOrder()
        assertEquals("Loading Dock", host.order(first).text("customerName"))
        val registered = Instant.parse("2020-01-01T00:00:00Z")
        host.publish(
            UserRegisteredIntegrationEvent(newId(), registered, host.buyer.userId, "b@example.com", "Bea", "Buyer"),
        )
        val body = host.orderBody(host.product("1.00") to 1, recipientName = "")
        val second = Uuid.parse(checkNotNull(host.send("POST", "/api/orders", host.buyer, body).json.text("orderId")))
        host.settle()
        assertEquals("Bea Buyer", host.order(second).text("customerName"))
        assertEquals("b@example.com", host.order(second).text("customerEmail"))
        assertEquals("Bea Buyer", host.placedEvent(second).recipientName)
        assertEquals("Loading Dock", host.order(first).text("customerName"), "an order keeps its snapshot")
    }

    @Test
    fun `stock decides between Confirmed and StockRejected, once`() = runBlocking {
        val confirmed = newOrder()
        val reserved = host.stockReserved(host.placedEvent(confirmed))
        host.publish(reserved)
        assertEquals("Confirmed", status(confirmed))
        host.publish(reserved)
        host.publish(host.stockRejected(host.placedEvent(confirmed), "too late"))
        assertEquals("Confirmed", status(confirmed))

        val rejected = newOrder()
        host.publish(host.stockRejected(host.placedEvent(rejected), "SKU-1: 0 left"))
        val order = host.order(rejected)
        assertEquals("StockRejected" to "SKU-1: 0 left", order.text("status") to order.text("rejectionReason"))
        host.publish(dispatched(rejected))
        host.publish(delivered(rejected))
        assertEquals("StockRejected", status(rejected))
    }

    @Test
    fun `an event about an unknown order is consumed`() = runBlocking {
        val unknown = newId()
        listOf(started(unknown), dispatched(unknown), delivered(unknown), accepted(unknown)).forEach { host.publish(it) }
        assertEquals(4, host.count("SELECT COUNT(*) FROM orders.inbox_messages"))
        assertEquals(0, host.count("SELECT COUNT(*) FROM orders.orders"))
    }

    @Test
    fun `fulfilment events may overtake each other and the stock event`() = runBlocking {
        val id = newOrder()
        host.publish(started(id))
        assertEquals("PendingStock", status(id))
        val refused = cancel(id)
        assertEquals(409 to "Orders.FulfilmentStarted", refused.status to refused.title)

        host.publish(delivered(id))
        assertEquals("Delivered", status(id))
        assertNull(host.order(id).text("carrier"))
        host.publish(dispatched(id))
        host.publish(dispatched(id, carrier = "UPS"))
        host.publish(host.stockReserved(host.placedEvent(id)))
        val order = host.order(id)
        assertEquals(listOf("Delivered", "DHL", "T-1"), listOf("status", "carrier", "trackingCode").map { order.text(it) })
    }

    @Test
    fun `an accepted cancellation is final`() = runBlocking {
        val id = newOrder()
        host.publish(accepted(id))
        assertEquals("PendingStock", status(id), "nobody asked to cancel")
        assertEquals(204, cancel(id).status)
        host.publish(accepted(id))
        assertEquals("Cancelled", status(id))
        host.publish(started(id))
        host.publish(dispatched(id))
        host.publish(delivered(id))
        assertEquals("Cancelled", status(id))
        assertEquals("Orders.CannotCancel", cancel(id).title)
    }

    @Test
    fun `a refused cancellation returns the order to Confirmed`() = runBlocking {
        val id = newOrder()
        assertEquals(204, cancel(id).status)
        host.publish(started(id))
        val order = host.order(id)
        assertEquals("Confirmed" to null, order.text("status") to order.text("cancellationReason"))
        assertEquals("Orders.FulfilmentStarted", cancel(id).title)
        host.publish(dispatched(id))
        assertEquals("Shipped", status(id))
        host.publish(delivered(id))
        assertEquals("Delivered", status(id))
    }
}
