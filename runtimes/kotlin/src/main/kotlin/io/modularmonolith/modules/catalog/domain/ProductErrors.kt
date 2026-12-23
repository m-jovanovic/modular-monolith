package io.modularmonolith.modules.catalog.domain

import io.modularmonolith.common.domain.DomainError
import io.modularmonolith.common.domain.Money
import kotlin.uuid.Uuid

object ProductErrors {
    val nonPositivePrice = DomainError.Problem("Catalog.NonPositivePrice", "Unit price must be greater than zero.")
    val priceTooLarge =
        DomainError.Problem("Catalog.PriceTooLarge", "Unit price must not be larger than ${Money.MAX}.")
    val cannotPublishDiscontinued =
        DomainError.Problem("Catalog.CannotPublishDiscontinued", "A discontinued product cannot be republished.")
    val alreadyPublished =
        DomainError.Conflict("Catalog.AlreadyPublished", "Product is already active in the catalog.")
    val discontinued =
        DomainError.Problem("Catalog.ProductDiscontinued", "Discontinued products cannot be modified.")
    val notActive = DomainError.Problem("Catalog.NotActive", "Only active or draft products can be discontinued.")

    fun notFound(id: Uuid) = DomainError.NotFound("Catalog.ProductNotFound", "Product '$id' was not found.")

    fun duplicateSku(sku: String) =
        DomainError.Conflict("Catalog.DuplicateSku", "A product with SKU '$sku' already exists.")
}
