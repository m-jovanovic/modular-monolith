package io.modularmonolith.integration

import io.modularmonolith.common.domain.newId
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.uuid.Uuid

/** The HTTP API of the Shipments module, and what Orders hears of it. */
@NeedsPostgres
class ShipmentsApiTests {
    private val host = OrderingHost()

    @AfterTest
    fun close() = host.close()

    private suspend fun act(id: Uuid, action: String, body: String? = null) =
        host.send("POST", "/api/shipments/$id/$action", host.staff, body)

    @Test
    fun `a shipment goes from picking to delivery and takes its order along`() = runBlocking {
        val (orderId, id) = host.confirmedOrder()
        val pending = host.get("/api/shipments/$id", host.buyer)
        assertEquals("Pending", pending.text("status"))
        assertEquals("$orderId", pending.text("orderId"))
        assertEquals("Loading Dock", pending.text("recipientName"))
        assertEquals(listOf<String?>("1"), pending.getValue("items").texts("quantity"))
        assertNull(pending.text("dispatchedAtUtc"))

        assertEquals(204, act(id, "start-picking").status)
        assertEquals("Picking", host.shipment(id).text("status"))
        val again = act(id, "start-picking")
        assertEquals(409 to "Shipments.InvalidTransition", again.status to again.title)
        assertEquals(204, act(id, "pack").status)
        host.settle()
        assertEquals("Orders.FulfilmentStarted", host.send("POST", "/api/orders/$orderId/cancel", host.buyer).title)

        assertEquals("Shipments.InvalidTransition", act(id, "deliver").title)
        assertEquals(204, act(id, "dispatch", """{"carrier":" DHL ","trackingCode":" ab-1 "}""").status)
        host.settle()
        val shipped = host.order(orderId)
        assertEquals(listOf("Shipped", "DHL", "AB-1"), listOf("status", "carrier", "trackingCode").map { shipped.text(it) })

        assertEquals(204, act(id, "deliver").status)
        host.settle()
        assertEquals("Delivered", host.order(orderId).text("status"))
        val delivered = host.shipment(id)
        assertEquals("Delivered", delivered.text("status"))
        assertNotNull(delivered.text("dispatchedAtUtc"))
        assertNotNull(delivered.text("deliveredAtUtc"))
        assertEquals(1, host.count("SELECT COUNT(*) FROM shipments.outbox_messages WHERE type LIKE '%FulfilmentStarted%'"))
    }

    @Test
    fun `a pending shipment can be dispatched at once with a generated tracking code`() = runBlocking {
        val (orderId, id) = host.confirmedOrder()
        assertEquals(204, act(id, "dispatch", """{"carrier":"DHL","trackingCode":null}""").status)
        val code = "TRK-" + id.toHexString().takeLast(12).uppercase()
        assertEquals(code, host.shipment(id).text("trackingCode"))
        host.settle()
        assertEquals("Shipped" to code, host.order(orderId).let { it.text("status") to it.text("trackingCode") })
    }

    @Test
    fun `invalid input and unknown shipments are refused`() = runBlocking {
        val id = newId()
        suspend fun codes(body: String) = act(id, "dispatch", body).errorCodes
        assertEquals(
            listOf<String?>("Carrier.NotEmpty", "TrackingCode.MaxLength"),
            codes("""{"carrier":"","trackingCode":"${"t".repeat(81)}"}"""),
        )
        assertEquals(listOf<String?>("Carrier.MaxLength"), codes("""{"carrier":"${"c".repeat(81)}"}"""))
        // Each of these becomes two letters in upper case, which the column could not hold.
        assertEquals(
            listOf<String?>("TrackingCode.MaxLength"),
            codes("""{"carrier":"DHL","trackingCode":"${"\u00DF".repeat(41)}"}"""),
        )
        for (action in listOf("start-picking", "pack", "deliver")) {
            val unknown = act(id, action)
            assertEquals(404 to "Shipments.NotFound", unknown.status to unknown.title)
            assertEquals(listOf<String?>("ShipmentId.NotEmpty"), act(Uuid.NIL, action).errorCodes)
        }
        assertEquals(404, act(id, "dispatch", """{"carrier":"DHL"}""").status)
        assertEquals("Shipments.NotFound", host.send("GET", "/api/shipments/$id", host.staff).title)
        assertEquals(403, host.send("POST", "/api/shipments/$id/pack", host.buyer).status)
    }

    @Test
    fun `customers see only what they bought, and staff everything`() = runBlocking {
        val (_, mine) = host.confirmedOrder()
        val (_, theirs) = host.confirmedOrder(host.customer())
        val (_, historical) = host.confirmedOrder()
        host.database.execute("UPDATE shipments.shipments SET customer_id = NULL WHERE id = ?", historical)

        val visible = host.get("/api/shipments", host.buyer)
        assertEquals(listOf<String?>("$mine"), visible.getValue("items").texts("id"))
        for (hidden in listOf(theirs, historical)) {
            assertEquals(404, host.send("GET", "/api/shipments/$hidden", host.buyer).status)
            assertEquals(200, host.send("GET", "/api/shipments/$hidden", host.staff).status)
        }
        val all = host.get("/api/shipments", host.staff)
        assertEquals(listOf<String?>("$historical", "$theirs", "$mine"), all.getValue("items").texts("id"))
        assertEquals(204, act(mine, "pack").status)
        val packed = host.get("/api/shipments?status=Packed", host.staff)
        assertEquals(listOf<String?>("$mine"), packed.getValue("items").texts("id"))
        val beyond = host.get("/api/shipments?page=2&pageSize=5", host.staff)
        assertEquals("3" to 0, beyond.text("totalCount") to beyond.getValue("items").jsonArray.size)
    }

    @Test
    fun `of concurrent dispatches one wins and the others are conflicts`() = runBlocking {
        val (_, id) = host.confirmedOrder()
        val statuses = List(6) { async { act(id, "dispatch", """{"carrier":"DHL"}""").status } }.awaitAll()
        assertEquals(listOf(204) + List(5) { 409 }, statuses.sorted())
        assertEquals(1, host.count("SELECT COUNT(*) FROM shipments.outbox_messages WHERE type LIKE '%Dispatched%'"))
    }
}
