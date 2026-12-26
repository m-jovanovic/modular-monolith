package io.modularmonolith.unit

import io.modularmonolith.common.domain.DomainError
import io.modularmonolith.common.domain.Money
import io.modularmonolith.common.domain.Ok
import io.modularmonolith.modules.catalog.domain.Category
import io.modularmonolith.modules.catalog.domain.Product
import io.modularmonolith.modules.catalog.domain.ProductDiscontinuedDomainEvent
import io.modularmonolith.modules.catalog.domain.ProductPriceUpdatedDomainEvent
import io.modularmonolith.modules.catalog.domain.ProductPublishedDomainEvent
import io.modularmonolith.modules.catalog.domain.ProductStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

class CatalogDomainTests {
    private val now = Instant.parse("2026-01-01T00:00:00Z")

    private fun draft() = assertIs<Ok<Product>>(
        Product.createDraft(Uuid.generateV7(), " ab-1 ", " Name ", " d ", Money.of("5"), " eur ", 10, now),
    ).value

    private fun code(result: Any) = assertIs<DomainError>(result).code

    @Test
    fun `a new product is a normalised draft`() {
        val product = draft()
        assertEquals(listOf("AB-1", "Name", "d", "EUR"), listOf(product.sku, product.name, product.description, product.currency))
        assertEquals(ProductStatus.Draft, product.status)
        assertTrue(product.takeDomainEvents().isEmpty())
        val category = Category.create(" My-Slug ", " N ", " D ", now)
        assertEquals(listOf("my-slug", "N", "D"), listOf(category.slug, category.name, category.description))
    }

    @Test
    fun `a price must be positive and fit its column`() {
        assertEquals("Catalog.NonPositivePrice", code(Product.createDraft(Uuid.NIL, "s", "n", "", Money.ZERO, "USD", 1, now)))
        assertEquals(
            "Catalog.PriceTooLarge",
            code(Product.createDraft(Uuid.NIL, "s", "n", "", Money.of("1e17"), "USD", 1, now)),
        )
        assertEquals("Catalog.NonPositivePrice", code(draft().updatePrice(Money.ZERO, now)))
    }

    @Test
    fun `goes from draft to active to discontinued and tells others only about an active product`() {
        val product = draft()
        product.updatePrice(Money.of("6"), now)
        assertTrue(product.takeDomainEvents().isEmpty(), "a draft is unknown outside")
        product.publish(now)
        assertIs<ProductPublishedDomainEvent>(product.takeDomainEvents().single())
        assertEquals("Catalog.AlreadyPublished", code(product.publish(now)))
        product.updatePrice(Money.of("6.00"), now)
        assertTrue(product.takeDomainEvents().isEmpty(), "the same price")
        product.updatePrice(Money.of("7"), now)
        assertEquals(Money.of("6"), assertIs<ProductPriceUpdatedDomainEvent>(product.takeDomainEvents().single()).previousUnitPrice)
        product.updateDetails(" New ", " text ", 2, now)
        assertEquals("New", product.name)
        product.discontinue(now)
        assertIs<ProductDiscontinuedDomainEvent>(product.takeDomainEvents().single())
        assertEquals("Catalog.NotActive", code(product.discontinue(now)))
        assertEquals("Catalog.CannotPublishDiscontinued", code(product.publish(now)))
        assertEquals("Catalog.ProductDiscontinued", code(product.updatePrice(Money.of("8"), now)))
        assertEquals("Catalog.ProductDiscontinued", code(product.updateDetails("x", "", 1, now)))
    }

    @Test
    fun `discontinuing a draft tells nobody`() {
        val product = draft()
        product.discontinue(now)
        assertTrue(product.takeDomainEvents().isEmpty())
    }
}
