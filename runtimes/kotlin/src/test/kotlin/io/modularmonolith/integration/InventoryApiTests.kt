package io.modularmonolith.integration

import io.modularmonolith.api.ApiHost
import io.modularmonolith.common.AppConfig
import io.modularmonolith.common.domain.newId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** Every Inventory endpoint over HTTP, on the complete application with the demo data. */
@NeedsPostgres
class InventoryApiTests {
    private val test = TestDatabase()
    private val host = ApiHost(
        AppConfig(
            mapOf(
                "DATABASE_URL" to test.url, "PORT" to "0", "ASPNETCORE_ENVIRONMENT" to "Development",
                "Database__SeedDemoData" to "true", "RateLimiting__AuthPermitLimit" to "1000",
            ),
        ),
    )
    private val http = HttpClient.newHttpClient()

    @AfterTest
    fun close() {
        http.close()
        runBlocking { host.stop() }
        test.close()
    }

    private class Answer(val status: Int, val body: String) {
        val json: JsonElement get() = Json.parseToJsonElement(body)
        val title: String get() = json.jsonObject.getValue("title").jsonPrimitive.content
    }

    private suspend fun call(method: String, path: String, token: String? = null, body: String? = null): Answer {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:${host.port()}$path"))
            .method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
        if (body != null) request.header("Content-Type", "application/json")
        if (token != null) request.header("Authorization", "Bearer $token")
        val response = http.sendAsync(request.build(), HttpResponse.BodyHandlers.ofString()).await()
        return Answer(response.statusCode(), response.body())
    }

    private suspend fun signIn(email: String, password: String): String =
        call("POST", "/api/users/login", body = """{"email":"$email","password":"$password"}""")
            .json.jsonObject.getValue("accessToken").jsonPrimitive.content

    private suspend fun warehouse() = signIn("warehouse@example.com", "Demo!Warehouse123")

    private fun JsonElement.text(name: String) = jsonObject.getValue(name).jsonPrimitive.content

    private fun JsonElement.number(name: String) = jsonObject.getValue(name).jsonPrimitive.int

    private suspend fun items(query: String = "?pageSize=100") =
        call("GET", "/api/inventory/stock$query").json.jsonObject.getValue("items").jsonArray

    private suspend fun productId(sku: String) = items().single { it.text("sku") == sku }.text("productId")

    private fun errorCodes(answer: Answer) =
        answer.json.jsonObject.getValue("errors").jsonArray.map { it.text("code") }.sorted()

    @Test
    fun `stock is listed, restocked and adjusted, with the ledger behind it`() = runBlocking {
        host.start()
        val token = warehouse()
        assertEquals(
            listOf("EDG-GW-PRO", "GPU-MOD-H200", "OPT-QSFP-DD", "SRV-BLADE-X2", "SW-TOR-400G"),
            items().map { it.text("sku") },
        )
        assertEquals(listOf("GPU-MOD-H200"), items("?lowStockOnly=true").map { it.text("sku") })
        assertEquals("GPU-MOD-H200", items("?lowStockFirst=true&pageSize=1").single().text("sku"))
        assertEquals("GPU-MOD-H200", items("?status=LowStock&search=gpu-mod").single().text("sku"))
        assertEquals(0, items("?status=InStock&search=gpu-mod").size)
        val page = call("GET", "/api/inventory/stock?page=9").json
        assertEquals(5, page.number("totalCount"))
        assertEquals(400, call("GET", "/api/inventory/stock?lowStockOnly=x").status)

        val id = productId("GPU-MOD-H200")
        val before = call("GET", "/api/inventory/stock/$id").json
        assertEquals(2, before.number("availableQuantity"))
        assertEquals("true", before.text("isLowStock"))
        val missing = call("GET", "/api/inventory/stock/${newId()}")
        assertEquals("Inventory.StockItemNotFound", missing.title)
        assertEquals(404, call("GET", "/api/inventory/stock/nope").status)

        val restock = "/api/inventory/stock/$id/restock"
        assertEquals(401, call("POST", restock, body = "{}").status)
        val buyer = signIn("buyer@example.com", "Demo!Buyer123")
        assertEquals(403, call("POST", restock, buyer, "{}").status)
        assertEquals(403, call("GET", "/api/inventory/movements", buyer).status)
        assertEquals(204, call("POST", restock, token, """{"quantity":3,"reference":"Dock 4"}""").status)
        assertEquals(204, call("POST", restock, token, """{"quantity":1}""").status)
        assertEquals(
            listOf("Quantity.GreaterThan", "Reference.MaxLength"),
            errorCodes(call("POST", restock, token, """{"reference":"${"r".repeat(251)}"}""")),
        )
        assertEquals(404, call("POST", "/api/inventory/stock/${newId()}/restock", token, """{"quantity":1}""").status)

        val adjust = "/api/inventory/stock/$id/adjust"
        val body = """{"quantityDelta":-5,"reorderThreshold":1,"reason":"count"}"""
        assertEquals(204, call("PUT", adjust, token, body).status)
        assertEquals(listOf("Reason.NotEmpty"), errorCodes(call("PUT", adjust, token, """{"quantityDelta":1}""")))
        assertEquals(
            "Inventory.NegativeOnHand",
            call("PUT", adjust, token, """{"quantityDelta":-100,"reason":"x"}""").title,
        )
        assertEquals(404, call("PUT", "/api/inventory/stock/${newId()}/adjust", token, body).status)
        val after = call("GET", "/api/inventory/stock/$id").json
        assertEquals(1, after.number("quantityOnHand"))
        assertEquals(1, after.number("reorderThreshold"))

        val movements = call("GET", "/api/inventory/movements?productId=$id", token).json.jsonArray
        assertEquals(
            listOf("Adjustment", "Restock", "Restock", "InitialStock"), movements.map { it.text("movementType") },
        )
        assertEquals("Manual warehouse restock", movements[1].text("reference"))
        assertEquals(1, call("GET", "/api/inventory/movements?limit=0", token).json.jsonArray.size)
    }

    @Test
    fun `purchase orders are received idempotently and cancelled`() = runBlocking {
        host.start()
        val token = warehouse()
        val product = productId("SW-TOR-400G")
        val path = "/api/inventory/purchase-orders"
        suspend fun create(quantity: Int, supplier: String = " Northline ") =
            call("POST", path, token, """{"productId":"$product","supplier":"$supplier","quantity":$quantity}""")
                .also { assertEquals(201, it.status) }.json.text("purchaseOrderId")

        suspend fun receive(order: String, quantity: Int, reference: String) = call(
            "POST", "$path/$order/receive", token, """{"quantity":$quantity,"receiptReference":"$reference"}""",
        )

        suspend fun read(order: String) = call("GET", "$path?pageSize=100", token)
            .json.jsonObject.getValue("items").jsonArray.single { it.text("id") == order }

        assertEquals(401, call("GET", path).status)
        assertEquals(0, call("GET", path, token).json.number("totalCount"))
        assertEquals(
            listOf("ProductId.NotEmpty", "Quantity.OutOfRange", "Supplier.NotEmpty"),
            errorCodes(call("POST", path, token, """{"supplier":"  "}""")),
        )
        assertEquals(
            "Inventory.StockItemNotFound",
            call("POST", path, token, """{"productId":"${newId()}","supplier":"N","quantity":1}""").title,
        )

        val first = create(7)
        assertEquals("Northline", read(first).text("supplier"))
        val duplicates = coroutineScope {
            List(6) { async(Dispatchers.Default) { receive(first, 3, "Delivery 71") } }.awaitAll()
        }
        assertEquals(List(6) { 204 }, duplicates.map { it.status })
        assertEquals("PartiallyReceived", read(first).text("status"))
        assertEquals(3, read(first).number("receivedQuantity"))
        val outstanding = call("GET", "$path?search=northline&status=Outstanding", token).json
        assertEquals(first, outstanding.jsonObject.getValue("items").jsonArray.single().text("id"))
        val overview = "/api/inventory/overview"
        val totals = call("GET", overview, token).json
        assertEquals(1, totals.number("outstandingPurchaseOrderCount"))
        assertEquals(4, totals.number("quantityOnOrder"))
        val publicTotals = call("GET", overview).json
        assertEquals(items().sumOf { it.number("availableQuantity") }, publicTotals.number("availableQuantity"))
        assertEquals("null", publicTotals.text("quantityOnOrder"))
        assertEquals("null", publicTotals.text("outstandingPurchaseOrderCount"))
        assertEquals("Inventory.ReceiptConflict", receive(first, 2, "Delivery 71").title)
        assertEquals("Inventory.OverReceipt", receive(first, 5, "Too many").title)
        assertEquals(204, call("POST", "$path/$first/cancel", token).status)
        assertEquals(0, call("GET", "$path?status=Outstanding", token).json.number("totalCount"))
        assertEquals(1, call("GET", "$path?status=Cancelled", token).json.number("totalCount"))
        assertEquals(204, call("POST", "$path/$first/cancel", token).status)
        assertEquals(204, receive(first, 3, " Delivery 71 ").status)
        assertEquals("Inventory.PurchaseOrderClosed", receive(first, 1, "Later").title)

        val second = create(2)
        val competing = coroutineScope {
            listOf("Truck A", "Truck B").map { async(Dispatchers.Default) { receive(second, 2, it) } }.awaitAll()
        }
        assertEquals(listOf(204, 409), competing.map { it.status }.sorted())
        assertEquals("Received", read(second).text("status"))
        assertEquals("Inventory.PurchaseOrderClosed", call("POST", "$path/$second/cancel", token).title)
        assertEquals(12 + 3 + 2, call("GET", "/api/inventory/stock/$product").json.number("quantityOnHand"))
        assertEquals(2, call("GET", path, token).json.number("totalCount"))
        assertEquals(second, call("GET", "$path?pageSize=1", token).json.jsonObject.getValue("items").jsonArray.single().text("id"))

        assertEquals("Inventory.PurchaseOrderNotFound", receive("${newId()}", 1, "x").title)
        assertEquals("Inventory.PurchaseOrderNotFound", call("POST", "$path/${newId()}/cancel", token).title)
        assertEquals(
            listOf("Quantity.OutOfRange", "ReceiptReference.NotEmpty"), errorCodes(receive(first, 0, " ")),
        )
    }

    @Test
    fun `a discontinued or overfull product takes no more stock`() = runBlocking {
        host.start()
        val token = warehouse()
        val product = productId("OPT-QSFP-DD")
        val path = "/api/inventory/purchase-orders"
        val create = """{"productId":"$product","supplier":"N","quantity":5}"""
        val order = call("POST", path, token, create).json.text("purchaseOrderId")
        val receive = """{"quantity":5,"receiptReference":"R"}"""

        test.database.execute(
            "UPDATE inventory.stock_items SET quantity_on_hand = 2147483646 WHERE sku = 'OPT-QSFP-DD'",
        )
        assertEquals("Inventory.StockCapacityExceeded", call("POST", "$path/$order/receive", token, receive).title)
        val overfill = """{"quantity":5}"""
        assertEquals(
            "Inventory.StockCapacityExceeded",
            call("POST", "/api/inventory/stock/$product/restock", token, overfill).title,
        )

        test.database.execute("UPDATE inventory.stock_items SET is_discontinued = true WHERE sku = 'OPT-QSFP-DD'")
        assertEquals("Inventory.ProductDiscontinued", call("POST", path, token, create).title)
        assertEquals("Inventory.ProductDiscontinued", call("POST", "$path/$order/receive", token, receive).title)
        assertEquals(
            "Inventory.DiscontinuedProduct",
            call("POST", "/api/inventory/stock/$product/restock", token, overfill).title,
        )
        assertContains(call("GET", "/api/inventory/stock/$product").body, "\"isDiscontinued\":true")
    }
}
