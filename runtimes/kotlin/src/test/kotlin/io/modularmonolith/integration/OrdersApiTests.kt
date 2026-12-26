package io.modularmonolith.integration

import io.modularmonolith.common.domain.Money
import io.modularmonolith.common.domain.newId
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/** The HTTP API of the Orders module. */
@NeedsPostgres
class OrdersApiTests {
    private val host = OrderingHost()

    @AfterTest
    fun close() = host.close()

    private suspend fun place(body: String, key: String? = null, caller: OrderingHost.Caller = host.buyer) =
        if (key == null) host.send("POST", "/api/orders", caller, body)
        else host.send("POST", "/api/orders", caller, body, "Idempotency-Key" to key)

    private suspend fun orderCount() = host.count("SELECT COUNT(*) FROM orders.orders")

    @Test
    fun `placing an order consolidates its lines and stores exact amounts`() = runBlocking {
        val cable = host.product("2.68", sku = "B-CABLE")
        val blade = host.product("10.10", sku = "A-BLADE")
        val response = place(host.orderBody(cable to 1, blade to 1, cable to 2))
        assertEquals(201, response.status)
        val id = response.json.text("orderId")
        assertEquals("/api/orders/$id", response.headers.firstValue("Location").orElse(""))

        val order = host.get("/api/orders/$id", host.buyer)
        assertEquals("PendingStock", order.text("status"))
        assertEquals("18.14", order.text("totalAmount"))
        assertEquals("USD", order.text("currency"))
        assertEquals(host.buyer.userId.toString(), order.text("customerId"))
        assertEquals("Loading Dock", order.text("customerName"), "the fallback customer is named after the recipient")
        assertEquals("buyer@example.com", order.text("customerEmail"))
        assertEquals(JsonNull, order["carrier"])
        val items = order.getValue("items")
        assertEquals(listOf<String?>("A-BLADE", "B-CABLE"), items.texts("sku"))
        assertEquals(listOf<String?>("1", "3"), items.texts("quantity"))
        assertEquals(listOf<String?>("10.10", "8.04"), items.texts("lineTotal"))

        host.settle()
        val placed = host.placedEvent(Uuid.parse(checkNotNull(id)))
        assertEquals("Loading Dock", placed.recipientName)
        assertEquals(order.text("orderNumber"), placed.orderNumber)
        assertEquals(setOf(cable to 3, blade to 1), placed.items.map { it.productId to it.quantity }.toSet())
        assertEquals(Money.of("2.68"), placed.items.single { it.productId == cable }.unitPrice)
    }

    @Test
    fun `invalid input names every field, and nothing is stored`() = runBlocking {
        val empty = place("{}")
        assertEquals(400, empty.status)
        assertEquals(
            listOf<String?>(
                "ShippingStreet.NotEmpty", "ShippingCity.NotEmpty", "ShippingCountry.NotEmpty",
                "ShippingPostalCode.NotEmpty", "Items.NotEmpty",
            ),
            empty.errorCodes,
        )
        val limits = place(
            """{"recipientName":"${"r".repeat(201)}","shippingStreet":"${"s".repeat(251)}",
               "shippingCity":"${"c".repeat(101)}","shippingCountry":"${"c".repeat(101)}",
               "shippingPostalCode":"${"p".repeat(31)}",
               "items":[{"quantity":0},{"productId":"${newId()}","quantity":10001},null]}""",
            key = "k".repeat(101),
        )
        assertEquals(
            listOf<String?>(
                "RecipientName.MaxLength", "ShippingStreet.MaxLength", "ShippingCity.MaxLength",
                "ShippingCountry.MaxLength", "ShippingPostalCode.MaxLength", "IdempotencyKey.MaxLength",
                "Items[0].ProductId.NotEmpty", "Items[0].Quantity.GreaterThan", "Items[1].Quantity.LessThanOrEqual",
                "Items[2].ProductId.NotEmpty", "Items[2].Quantity.GreaterThan",
            ),
            limits.errorCodes,
        )
        val tooManyLines = Array(101) { newId() to 1 }
        assertEquals(listOf<String?>("Items.MaxLength"), place(host.orderBody(*tooManyLines)).errorCodes)
        assertEquals(listOf<String?>("Request.InvalidJson"), place("""{"items":[{"quantity":"1"}]}""").errorCodes)
        assertEquals(0, orderCount())
    }

    @Test
    fun `an order the catalog or the money columns cannot carry is refused`() = runBlocking {
        val dollars = host.product("10.00")
        val euros = host.product("10.00", "EUR")
        val huge = host.product("9999999999999999.99")
        assertEquals("Orders.ProductUnavailable", place(host.orderBody(dollars to 1, newId() to 1)).title)
        assertEquals("Orders.MixedCurrencies", place(host.orderBody(dollars to 1, euros to 1)).title)
        val tooLarge = place(host.orderBody(huge to 2))
        assertEquals(400 to "Orders.AmountTooLarge", tooLarge.status to tooLarge.title)
        val stranger = host.send("POST", "/api/orders", host.customer(), host.orderBody(dollars to 1), email = "")
        assertEquals(404 to "Orders.CustomerNotFound", stranger.status to stranger.title)
        assertEquals(0, orderCount())
        host.settle()
        assertEquals(0, host.published.size)
    }

    @Test
    fun `retries with one key get one order, also when they race`() = runBlocking {
        val body = host.orderBody(host.product("80.00") to 2)
        val responses = List(8) { async { place(body, "checkout-1") } }.awaitAll()
        assertEquals(List(8) { 201 }, responses.map { it.status })
        val id = responses.map { it.json.text("orderId") }.distinct().single()
        assertEquals(id, place(body, " checkout-1 ").json.text("orderId"))
        assertEquals(1, orderCount())
        assertEquals(1, host.count("SELECT COUNT(*) FROM orders.outbox_messages"))

        val other = place(body, "checkout-1", host.staff)
        assertEquals(201, other.status)
        assertNotEquals(id, other.json.text("orderId"), "a key belongs to one customer")
        assertNotEquals(place(body).json.text("orderId"), place(body, "").json.text("orderId"))
        assertEquals(4, orderCount())
    }

    @Test
    fun `a request that loses the race for its key gets the order that won`() = runBlocking {
        val body = host.orderBody(host.product("80.00") to 1)
        var winner: String? = null
        host.onCatalogCall = {
            host.onCatalogCall = {}
            winner = place(body, "checkout-2").json.text("orderId")
        }
        val loser = place(body, "checkout-2")
        assertEquals(201, loser.status)
        assertEquals(winner, loser.json.text("orderId"))
        assertEquals(1, orderCount())
    }

    @Test
    fun `the first orders of an unknown customer can race`() = runBlocking {
        val body = host.orderBody(host.product("1.00") to 1)
        val responses = List(6) { async { place(body) } }.awaitAll()
        assertEquals(List(6) { 201 }, responses.map { it.status })
        assertEquals(1, host.count("SELECT COUNT(*) FROM orders.customers"))
    }

    @Test
    fun `customers see and cancel only their own orders`() = runBlocking {
        val product = host.product("10.00")
        val mine = host.placeOrder(product)
        val theirs = host.placeOrder(product, caller = host.staff)
        val stranger = host.customer()

        suspend fun visible(path: String, caller: OrderingHost.Caller) =
            host.get(path, caller).getValue("items").texts("id").toSet()
        assertEquals(setOf<String?>("$mine"), visible("/api/orders?mineOnly=false", host.buyer))
        assertEquals(setOf<String?>("$mine", "$theirs"), visible("/api/orders", host.staff))
        assertEquals(setOf<String?>("$theirs"), visible("/api/orders?mineOnly=true", host.staff))
        assertEquals(emptySet(), visible("/api/orders", stranger))
        assertEquals("0", host.get("/api/orders/overview", stranger).text("totalOrders"))
        assertEquals("2", host.get("/api/orders/overview", host.staff).text("totalOrders"))

        val hidden = host.send("GET", "/api/orders/$mine", stranger)
        assertEquals(404 to "Orders.NotFound", hidden.status to hidden.title)
        val refused = host.send("POST", "/api/orders/$mine/cancel", stranger)
        assertEquals(404 to "Orders.NotFound", refused.status to refused.title)
        assertEquals(204, host.send("POST", "/api/orders/$mine/cancel", host.staff).status)

        assertEquals(401, host.send("GET", "/api/orders", null).status)
        assertEquals(403, host.send("GET", "/api/orders", OrderingHost.Caller(newId(), "users:read")).status)
    }

    @Test
    fun `lists filter by status and page from new to old without losing a row`() = runBlocking {
        val product = host.product("10.00")
        val ids = List(5) { "${host.placeOrder(product)}" }
        assertEquals(204, host.send("POST", "/api/orders/${ids[0]}/cancel", host.buyer).status)
        val all = host.get("/api/orders?pageSize=100", host.buyer)
        assertEquals(ids.reversed(), all.getValue("items").texts("id"))

        val pending = host.get("/api/orders?status=%20PendingStock%20&pageSize=3", host.buyer)
        assertEquals("4", pending.text("totalCount"))
        assertEquals("true", pending.text("hasNextPage"))
        assertEquals(3, pending.getValue("items").jsonArray.size)
        assertEquals("5", host.get("/api/orders?status=", host.buyer).text("totalCount"))

        host.database.execute("UPDATE orders.orders SET created_at_utc = now()")
        val paged = (1..3).flatMap { host.get("/api/orders?page=$it&pageSize=2", host.buyer).getValue("items").texts("id") }
        assertEquals(5, paged.size)
        assertEquals(ids.toSet<String?>(), paged.toSet())
        val beyond = host.get("/api/orders?page=9", host.buyer)
        assertEquals("5", beyond.text("totalCount"))
        assertEquals(JsonArray(emptyList()), beyond["items"])
    }

    @Test
    fun `the overview counts every status and keeps currencies apart`() = runBlocking {
        val dollars = host.product("10.00")
        val euros = host.product("7.50", "EUR")
        val ids = List(7) { host.placeOrder(dollars) } + host.placeOrder(euros)
        val statuses = listOf(
            "PendingStock", "Confirmed", "Shipped", "Delivered", "StockRejected", "CancellationPending", "Cancelled",
            "PendingStock",
        )
        ids.zip(statuses).forEach { (id, status) ->
            host.database.execute("UPDATE orders.orders SET status = ? WHERE id = ?", status, id)
        }
        suspend fun overview() = host.get("/api/orders/overview", host.buyer)
        val overview = overview()
        assertEquals(
            listOf<String?>("8", "2", "1", "1", "1", "3"),
            listOf(
                "totalOrders", "pendingStockCount", "confirmedCount", "shippedCount", "deliveredCount",
                "rejectedOrCancelledCount",
            ).map { overview.text(it) },
        )
        assertEquals(listOf("USD" to "30.00"), revenue(overview), "EUR has no confirmed order yet")
        host.database.execute("UPDATE orders.orders SET status = 'Confirmed' WHERE id = ?", ids.last())
        assertEquals(listOf("EUR" to "7.50", "USD" to "30.00"), revenue(overview()))
    }

    private fun revenue(overview: JsonObject) = overview.getValue("confirmedRevenueByCurrency").jsonArray
        .map { it.jsonObject.text("currency") to it.jsonObject.text("amount") }

    @Test
    fun `cancelling takes an optional reason and reports what is wrong`() = runBlocking {
        val product = host.product("10.00")
        suspend fun cancel(id: Uuid, body: String?) = host.send("POST", "/api/orders/$id/cancel", host.buyer, body)
        val reasons = mapOf(
            null to "Cancelled via API",
            "null" to "Cancelled via API",
            "{}" to "Cancelled via API",
            """{"reason":null}""" to "Cancelled via API",
            """{"reason":" "}""" to "Customer requested cancellation",
            """{"reason":" Too slow "}""" to "Too slow",
        )
        for ((body, stored) in reasons) {
            val id = host.placeOrder(product)
            assertEquals(204, cancel(id, body).status)
            val order = host.order(id)
            assertEquals("CancellationPending" to stored, order.text("status") to order.text("cancellationReason"))
        }
        val id = host.placeOrder(product)
        assertEquals(listOf<String?>("Reason.MaxLength"), cancel(id, """{"reason":"${"x".repeat(501)}"}""").errorCodes)
        assertEquals(listOf<String?>("OrderId.NotEmpty"), cancel(Uuid.NIL, null).errorCodes)
        assertEquals("Orders.NotFound", cancel(newId(), null).title)
        assertEquals(404, host.send("GET", "/api/orders/not-a-guid", host.buyer).status)

        host.database.execute("UPDATE orders.orders SET status = 'Delivered' WHERE id = ?", id)
        val late = cancel(id, null)
        assertEquals(409 to "Orders.CannotCancel", late.status to late.title)
        assertTrue(host.count("SELECT COUNT(*) FROM orders.outbox_messages WHERE type LIKE 'OrderCancelled%'") == 6)
    }
}
