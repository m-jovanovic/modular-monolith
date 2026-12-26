package io.modularmonolith.modules.catalog.domain

import io.modularmonolith.common.domain.Done
import io.modularmonolith.common.domain.Entity
import io.modularmonolith.common.domain.Money
import io.modularmonolith.common.domain.Ok
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.newId
import kotlin.time.Instant
import kotlin.uuid.Uuid

enum class ProductStatus { Draft, Active, Discontinued }

/** Goes from draft to active to discontinued, and never back. Only an active product is known outside this module. */
class Product(
    val id: Uuid,
    val categoryId: Uuid,
    val sku: String,
    name: String,
    description: String,
    unitPrice: Money,
    val currency: String,
    weightGrams: Int,
    status: ProductStatus,
    val createdAtUtc: Instant,
    updatedAtUtc: Instant,
) : Entity() {
    var name: String = name
        private set
    var description: String = description
        private set
    var unitPrice: Money = unitPrice
        private set
    var weightGrams: Int = weightGrams
        private set
    var status: ProductStatus = status
        private set
    var updatedAtUtc: Instant = updatedAtUtc
        private set

    fun publish(now: Instant): Result<Unit> {
        when (status) {
            ProductStatus.Discontinued -> return ProductErrors.cannotPublishDiscontinued
            ProductStatus.Active -> return ProductErrors.alreadyPublished
            ProductStatus.Draft -> Unit
        }
        status = ProductStatus.Active
        updatedAtUtc = now
        raise(ProductPublishedDomainEvent(newId(), now, id, sku, name, unitPrice, currency))
        return Done
    }

    fun updateDetails(name: String, description: String, weightGrams: Int, now: Instant): Result<Unit> {
        if (status == ProductStatus.Discontinued) return ProductErrors.discontinued
        this.name = name.trim()
        this.description = description.trim()
        this.weightGrams = weightGrams
        updatedAtUtc = now
        return Done
    }

    /** Raises an event only for an active product whose price really changes. */
    fun updatePrice(newPrice: Money, now: Instant): Result<Unit> {
        if (status == ProductStatus.Discontinued) return ProductErrors.discontinued
        checkPrice(newPrice)?.let { return it }
        if (newPrice == unitPrice) return Done
        val previousPrice = unitPrice
        unitPrice = newPrice
        updatedAtUtc = now
        if (status == ProductStatus.Active) {
            raise(ProductPriceUpdatedDomainEvent(newId(), now, id, sku, previousPrice, newPrice, currency))
        }
        return Done
    }

    fun discontinue(now: Instant): Result<Unit> {
        if (status == ProductStatus.Discontinued) return ProductErrors.notActive
        val wasActive = status == ProductStatus.Active
        status = ProductStatus.Discontinued
        updatedAtUtc = now
        if (wasActive) {
            raise(ProductDiscontinuedDomainEvent(newId(), now, id, sku))
        }
        return Done
    }

    companion object {
        fun createDraft(
            categoryId: Uuid,
            sku: String,
            name: String,
            description: String,
            unitPrice: Money,
            currency: String,
            weightGrams: Int,
            now: Instant,
        ): Result<Product> {
            checkPrice(unitPrice)?.let { return it }
            return Ok(
                Product(
                    id = newId(),
                    categoryId = categoryId,
                    sku = normalizeSku(sku),
                    name = name.trim(),
                    description = description.trim(),
                    unitPrice = unitPrice,
                    currency = currency.trim().uppercase(),
                    weightGrams = weightGrams,
                    status = ProductStatus.Draft,
                    createdAtUtc = now,
                    updatedAtUtc = now,
                ),
            )
        }

        /** SKUs are unique whatever their case. */
        fun normalizeSku(sku: String): String = sku.trim().uppercase()

        private fun checkPrice(price: Money) = when {
            !price.isPositive -> ProductErrors.nonPositivePrice
            !price.fitsColumn -> ProductErrors.priceTooLarge
            else -> null
        }
    }
}
