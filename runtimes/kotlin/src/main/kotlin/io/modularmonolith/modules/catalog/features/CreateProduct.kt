package io.modularmonolith.modules.catalog.features

import io.modularmonolith.common.database.recoverUniqueViolation
import io.modularmonolith.common.domain.Money
import io.modularmonolith.common.domain.Ok
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.exactLength
import io.modularmonolith.common.domain.getOrElse
import io.modularmonolith.common.domain.greaterThan
import io.modularmonolith.common.domain.matches
import io.modularmonolith.common.domain.maxLength
import io.modularmonolith.common.domain.notBlank
import io.modularmonolith.common.domain.notEmpty
import io.modularmonolith.common.domain.price
import io.modularmonolith.common.domain.validate
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.created
import io.modularmonolith.common.web.toReply
import io.modularmonolith.modules.catalog.database.CatalogDb
import io.modularmonolith.modules.catalog.domain.CategoryErrors
import io.modularmonolith.modules.catalog.domain.Product
import io.modularmonolith.modules.catalog.domain.ProductErrors
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.uuid.Uuid

class CreateProduct(private val db: CatalogDb, private val clock: Clock) {
    @Serializable
    data class Command(
        val categoryId: Uuid = Uuid.NIL,
        val sku: String = "",
        val name: String = "",
        val description: String = "",
        val unitPrice: Money = Money.ZERO,
        val currency: String = "USD",
        val weightGrams: Int = 0,
        val publishImmediately: Boolean = true,
    )

    suspend fun handle(command: Command): Result<Uuid> {
        validate {
            field("CategoryId", command.categoryId).notEmpty()
            field("Sku", command.sku).notBlank().maxLength(40)
                .matches(CODE_FORMAT, "must contain only letters, digits, or hyphens.")
            field("Name", command.name).notBlank().maxLength(200)
            field("Description", command.description).maxLength(2000)
            field("UnitPrice", command.unitPrice).price()
            field("Currency", command.currency).notBlank().exactLength(3)
            field("WeightGrams", command.weightGrams).greaterThan(0)
        }?.let { return it }

        val sku = Product.normalizeSku(command.sku)
        return recoverUniqueViolation(CatalogDb.SKU_INDEX, onViolation = { ProductErrors.duplicateSku(sku) }) {
            db.transaction { create(command, sku) }
        }
    }

    private suspend fun create(command: Command, sku: String): Result<Uuid> {
        if (!db.categoryExists(command.categoryId)) return CategoryErrors.notFound(command.categoryId)
        if (db.skuExists(sku)) return ProductErrors.duplicateSku(sku)
        val now = clock.now()
        val product = Product.createDraft(
            command.categoryId, sku, command.name, command.description, command.unitPrice, command.currency,
            command.weightGrams, now,
        ).getOrElse { return it }
        if (command.publishImmediately) {
            product.publish(now).getOrElse { return it }
        }
        db.insert(product)
        return Ok(product.id)
    }
}

@Serializable
private class ProductCreated(val productId: Uuid)

fun ApiRoutes.createProduct(useCase: CreateProduct) =
    post("/api/catalog/products", permission = "catalog:modify") {
        useCase.handle(body()).toReply { id -> created("/api/catalog/products/$id", ProductCreated(id)) }
    }
