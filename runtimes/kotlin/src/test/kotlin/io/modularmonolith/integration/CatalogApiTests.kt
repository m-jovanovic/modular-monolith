package io.modularmonolith.integration

import io.modularmonolith.common.database.Database
import io.modularmonolith.modules.catalog.database.CatalogPublicQueries
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/** Every catalog use case through the API, including the requests that race each other. */
@NeedsPostgres
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CatalogApiTests {
    private lateinit var app: HostFixture
    private val database: Database get() = app.test.database
    private val categories = "/api/catalog/categories"
    private val products = "/api/catalog/products"

    @BeforeAll
    fun start(): Unit = runBlocking { app = HostFixture().start() }

    @AfterAll
    fun stop() = app.close()

    private fun unique() = Uuid.random().toHexString().takeLast(12)

    private fun post(path: String, body: String? = null) = app.call("POST", path, body, app.admin)

    private fun put(path: String, body: String) = app.call("PUT", path, body, app.admin)

    private fun category(slug: String = "c-${unique()}") =
        post(categories, """{"slug":"$slug","name":"Category $slug","description":"d"}""").expect(201).text("categoryId")

    private fun productBody(category: String, sku: String, publish: Boolean = true, name: String = "Product $sku") =
        """{"categoryId":"$category","sku":"$sku","name":"$name","description":"d","unitPrice":10.005,
           "currency":"usd","weightGrams":5,"publishImmediately":$publish}"""

    private fun product(publish: Boolean = true, category: String = category()): String =
        post(products, productBody(category, "p-${unique()}", publish)).expect(201).text("productId")

    private fun read(id: String) = app.call("GET", "$products/$id").expect(200)

    private suspend fun events(productId: String): List<String> = database.query(
        "SELECT type FROM catalog.outbox_messages WHERE content->>'productId' = ? ORDER BY occurred_on_utc, id", productId,
    ) { it.string("type").removeSuffix("DomainEvent.v1") }

    private suspend fun snapshot(vararg ids: String) =
        CatalogPublicQueries(database).activeProducts(ids.map(Uuid::parse))

    @Test
    fun `creates categories and lists them with their product counts`() {
        val slug = "  S-${unique()} "
        val created = post(categories, """{"slug":"${slug.trim()}","name":" Named ","description":" d "}""").expect(201)
        val id = created.text("categoryId")
        assertEquals("$categories/$id", created.header("Location"))
        product(category = id)
        val listed = app.call("GET", categories).expect(200).json.jsonArray.map { it.jsonObject }
            .single { it.getValue("id").jsonPrimitive.content == id }
        assertEquals("Named", listed.getValue("name").jsonPrimitive.content)
        assertEquals(slug.trim().lowercase(), listed.getValue("slug").jsonPrimitive.content)
        assertEquals("1", listed.getValue("productCount").jsonPrimitive.content)
        val again = post(categories, """{"slug":"${slug.trim().uppercase()}","name":"n"}""").expect(409)
        assertEquals("Catalog.CategorySlugExists", again.text("title"))
    }

    @Test
    fun `validates every field of a category and a product`() {
        val category = post(categories, """{"slug":"a b","name":"","description":"${"d".repeat(501)}"}""").expect(400)
        for (code in listOf("Slug.InvalidFormat", "Name.NotEmpty", "Description.MaxLength")) {
            assertContains(category.body, code)
        }
        val product = post(products, """{"sku":"","name":"${"n".repeat(201)}","unitPrice":0,"currency":"EURO"}""").expect(400)
        for (code in listOf("CategoryId.NotEmpty", "Sku.NotEmpty", "Name.MaxLength", "UnitPrice.GreaterThan", "Currency.Length", "WeightGrams.GreaterThan")) {
            assertContains(product.body, code)
        }
        val update = put("$products/${Uuid.NIL}", "{}").expect(400)
        assertContains(update.body, "Name.NotEmpty")
        assertContains(put("$products/${Uuid.NIL}/price", """{"unitPrice":1e30}""").expect(400).body, "UnitPrice.LessThanOrEqual")
    }

    @Test
    fun `creates a product in an existing category with a unique SKU`(): Unit = runBlocking {
        val missing = post(products, productBody(Uuid.generateV7().toString(), "x-1")).expect(404)
        assertEquals("Catalog.CategoryNotFound", missing.text("title"))
        val category = category()
        val sku = "sku-${unique()}"
        val created = post(products, productBody(category, sku)).expect(201)
        val id = created.text("productId")
        assertEquals("$products/$id", created.header("Location"))
        val product = read(id)
        assertEquals(sku.uppercase(), product.text("sku"))
        assertEquals("USD", product.text("currency"))
        assertEquals("10.00", product.text("unitPrice"))
        assertEquals("Active", product.text("status"))
        assertEquals("Catalog.DuplicateSku", post(products, productBody(category, sku.uppercase())).expect(409).text("title"))
        assertEquals(listOf("ProductPublished"), events(id))
        assertEquals("10.00", snapshot(id).getValue(Uuid.parse(id)).unitPrice.toString())
    }

    @Test
    fun `publishes, changes, reprices and discontinues a product`(): Unit = runBlocking {
        val id = product(publish = false)
        assertEquals("Draft", read(id).text("status"))
        assertTrue(snapshot(id).isEmpty())
        put("$products/$id/price", """{"unitPrice":11}""").expect(204)
        assertTrue(events(id).isEmpty())
        post("$products/$id/publish").expect(204)
        assertEquals("Catalog.AlreadyPublished", post("$products/$id/publish").expect(409).text("title"))
        put("$products/$id/price", """{"unitPrice":11.00}""").expect(204)
        put("$products/$id/price", """{"unitPrice":12}""").expect(204)
        put("$products/$id", """{"name":" Renamed ","description":"new","weightGrams":9}""").expect(204)
        assertEquals("Renamed", read(id).text("name"))
        assertEquals("9", read(id).text("weightGrams"))
        post("$products/$id/discontinue").expect(204)
        assertEquals("Catalog.NotActive", post("$products/$id/discontinue").expect(400).text("title"))
        assertEquals("Catalog.CannotPublishDiscontinued", post("$products/$id/publish").expect(400).text("title"))
        put("$products/$id/price", """{"unitPrice":13}""").expect(400)
        put("$products/$id", """{"name":"n","weightGrams":1}""").expect(400)
        assertEquals(listOf("ProductPublished", "ProductPriceUpdated", "ProductDiscontinued"), events(id))
        assertTrue(snapshot(id).isEmpty())
        assertTrue(snapshot().isEmpty())
    }

    @Test
    fun `an unknown product is not found by any endpoint`() {
        for (id in listOf(Uuid.generateV7().toString(), "nope")) {
            app.call("GET", "$products/$id").expect(404)
            post("$products/$id/publish").expect(404)
            post("$products/$id/discontinue").expect(404)
            put("$products/$id", """{"name":"n","weightGrams":1}""").expect(404)
            put("$products/$id/price", """{"unitPrice":1}""").expect(404)
        }
    }

    @Test
    fun `searches, filters and pages, also past the end`() {
        val category = category()
        val marker = "needle${unique()}"
        val ids = (1..3).map {
            post(products, productBody(category, "s$it-${unique()}", it < 3, "The $marker $it")).expect(201).text("productId")
        }
        fun page(query: String) = app.call("GET", "$products?$query").expect(200).json.jsonObject
        fun JsonObject.ids() = getValue("items").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }
        fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content

        val first = page("search=%20${marker.uppercase()}%20&pageSize=2")
        assertEquals(listOf(ids[2], ids[1]), first.ids())
        assertEquals("3", first.text("totalCount"))
        assertEquals("true", first.text("hasNextPage"))
        assertEquals(listOf(ids[0]), page("categoryId=$category&pageSize=2&page=2").ids())
        assertEquals(listOf(ids[2]), page("categoryId=$category&status=Draft").ids())
        val beyond = page("categoryId=$category&page=9")
        assertEquals(emptyList(), beyond.ids())
        assertEquals("3", beyond.text("totalCount"))
        assertEquals("0", page("search=$marker&status=Discontinued").text("totalCount"))
    }

    /** Sends the requests together and returns their statuses, sorted. */
    private suspend fun race(count: Int, method: String, path: String, body: (Int) -> String?): List<Int> =
        List(count) { app.send(app.request(method, path, body(it), app.admin)) }.map { it.await().statusCode() }.sorted()

    @Test
    fun `of concurrent requests for one slug or SKU exactly one succeeds`(): Unit = runBlocking {
        val expected = listOf(201) + List(11) { 409 }
        repeat(3) {
            val slug = "race-${unique()}"
            assertEquals(expected, race(12, "POST", categories) { """{"slug":"$slug","name":"n"}""" })
            val category = category()
            val sku = "race-${unique()}"
            assertEquals(expected, race(12, "POST", products) { productBody(category, sku) })
        }
    }

    @Test
    fun `concurrent changes of one product run one after the other`(): Unit = runBlocking {
        val id = product(publish = false)
        assertEquals(listOf(204) + List(7) { 409 }, race(8, "POST", "$products/$id/publish") { null })
        assertEquals(List(8) { 204 }, race(8, "PUT", "$products/$id/price") { """{"unitPrice":${20 + it}}""" })
        assertEquals(listOf(204) + List(7) { 400 }, race(8, "POST", "$products/$id/discontinue") { null })
        val events = events(id)
        assertEquals("ProductPublished", events.first())
        assertEquals("ProductDiscontinued", events.last())
        assertEquals(8, events.count { it == "ProductPriceUpdated" })
    }
}
