package io.modularmonolith.modules.catalog.features

import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.greaterThan
import io.modularmonolith.common.domain.maxLength
import io.modularmonolith.common.domain.notBlank
import io.modularmonolith.common.domain.validate
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.toNoContent
import io.modularmonolith.modules.catalog.database.CatalogDb
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.uuid.Uuid

class UpdateProductDetails(private val db: CatalogDb, private val clock: Clock) {
    @Serializable
    data class Command(val name: String = "", val description: String = "", val weightGrams: Int = 0)

    suspend fun handle(productId: Uuid, command: Command): Result<Unit> {
        validate {
            field("Name", command.name).notBlank().maxLength(200)
            field("Description", command.description).maxLength(2000)
            field("WeightGrams", command.weightGrams).greaterThan(0)
        }?.let { return it }

        return db.changeProduct(productId) {
            it.updateDetails(command.name, command.description, command.weightGrams, clock.now())
        }
    }
}

fun ApiRoutes.updateProductDetails(useCase: UpdateProductDetails) =
    put("/api/catalog/products/{id}", permission = "catalog:modify") {
        useCase.handle(uuid("id"), body()).toNoContent()
    }
