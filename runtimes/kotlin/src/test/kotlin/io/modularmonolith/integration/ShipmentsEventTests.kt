package io.modularmonolith.integration

import io.modularmonolith.common.domain.newId
import io.modularmonolith.modules.orders.contracts.OrderCancelledIntegrationEvent
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

/** Shipments decides between a cancellation and the start of fulfilment. */
@NeedsPostgres
class ShipmentsEventTests {
    private val host = OrderingHost()

    @AfterTest
    fun close() = host.close()

    private fun cancelled(orderId: Uuid) =
        OrderCancelledIntegrationEvent(newId(), Clock.System.now(), orderId, "ORD-1", "test")

    private suspend fun cancelOrder(id: Uuid) =
        assertEquals(204, host.send("POST", "/api/orders/$id/cancel", host.buyer).status)

    private suspend fun acceptedCount() =
        host.count("SELECT COUNT(*) FROM shipments.outbox_messages WHERE type = 'OrderCancellationAcceptedDomainEvent.v1'")

    @Test
    fun `an order gets one shipment, however often its stock is reported`() = runBlocking {
        val (orderId, shipmentId) = host.confirmedOrder()
        host.publish(host.stockReserved(host.placedEvent(orderId)))
        assertEquals(shipmentId, host.shipmentOf(orderId))
        assertEquals(1, host.count("SELECT COUNT(*) FROM shipments.shipments"))

        val another = host.placeOrder(host.product("1.00"))
        host.settle()
        List(6) { async { host.publish(host.stockReserved(host.placedEvent(another))) } }.awaitAll()
        assertEquals(2, host.count("SELECT COUNT(*) FROM shipments.shipments"))
        assertEquals(2, host.count("SELECT COUNT(*) FROM shipments.shipment_items"))
    }

    @Test
    fun `a pending shipment is cancelled with its order`() = runBlocking {
        val (orderId, shipmentId) = host.confirmedOrder()
        cancelOrder(orderId)
        assertEquals("CancellationPending", host.order(orderId).text("status"))
        host.settle()
        assertEquals("Cancelled", host.order(orderId).text("status"))
        assertEquals("Cancelled", host.shipment(shipmentId).text("status"))
        host.publish(cancelled(orderId))
        assertEquals(1, acceptedCount())
        val refused = host.send("POST", "/api/shipments/$shipmentId/start-picking", host.staff)
        assertEquals("Shipments.InvalidTransition", refused.title)
    }

    @Test
    fun `a cancellation handled first keeps a late reservation from creating a shipment`() = runBlocking {
        val orderId = host.placeOrder(host.product("1.00"))
        cancelOrder(orderId)
        host.settle()
        assertEquals("Cancelled", host.order(orderId).text("status"))
        host.publish(host.stockReserved(host.placedEvent(orderId)))
        assertNull(host.shipmentOf(orderId))
        assertEquals("Cancelled", host.order(orderId).text("status"))
    }

    @Test
    fun `a cancellation that lost against the warehouse is refused`() = runBlocking {
        val (orderId, shipmentId) = host.confirmedOrder()
        for (action in listOf("start-picking", "pack")) {
            assertEquals(204, host.send("POST", "/api/shipments/$shipmentId/$action", host.staff).status)
        }
        // Orders has not heard of the picking, because nothing has been delivered yet.
        cancelOrder(orderId)
        assertEquals(1, host.orders.outboxProcessor.processBatch())
        assertEquals("CancellationPending", host.order(orderId).text("status"))
        assertEquals("Packed", host.shipment(shipmentId).text("status"))
        assertEquals(0, acceptedCount())
        assertEquals(0, host.count("SELECT COUNT(*) FROM shipments.cancelled_orders"))

        host.settle()
        val order = host.order(orderId)
        assertEquals("Confirmed" to null, order.text("status") to order.text("cancellationReason"))
    }

    @Test
    fun `when a cancellation races the picker, exactly one of them wins`() = runBlocking {
        repeat(8) {
            val (orderId, shipmentId) = host.confirmedOrder()
            cancelOrder(orderId)
            val picking = async { host.send("POST", "/api/shipments/$shipmentId/start-picking", host.staff).status }
            host.settle()
            val picked = picking.await() == 204
            host.settle()
            val expected = if (picked) "Confirmed" to "Picking" else "Cancelled" to "Cancelled"
            assertEquals(expected, host.order(orderId).text("status") to host.shipment(shipmentId).text("status"))
        }
    }

    @Test
    fun `when a cancellation races the reservation, no shipment stays open`() = runBlocking {
        repeat(8) {
            val orderId = host.placeOrder(host.product("1.00"))
            host.settle()
            cancelOrder(orderId)
            val reserved = async { host.publish(host.stockReserved(host.placedEvent(orderId))) }
            host.settle()
            reserved.await()
            assertEquals("Cancelled", host.order(orderId).text("status"))
            val shipmentId = host.shipmentOf(orderId)
            if (shipmentId != null) assertEquals("Cancelled", host.shipment(shipmentId).text("status"))
        }
    }

    @Test
    fun `both handlers wait for the order lock that every runtime takes`() = runBlocking {
        val orderId = host.placeOrder(host.product("1.00"))
        host.settle()
        val reserved = host.stockReserved(host.placedEvent(orderId))
        for (event in listOf(reserved, cancelled(orderId))) {
            val delivery = host.database.transaction {
                host.database.execute("SELECT pg_advisory_xact_lock(hashtextextended('$orderId', 0))")
                // Launched from the test's scope, so it does not join this transaction.
                val waiting = launch { host.publish(event) }
                delay(300.milliseconds)
                assertTrue(waiting.isActive)
                waiting
            }
            delivery.join()
        }
        assertEquals("Cancelled", host.shipment(assertNotNull(host.shipmentOf(orderId))).text("status"))
    }
}
