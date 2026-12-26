package io.modularmonolith.modules.catalog.features

import io.modularmonolith.common.database.recoverUniqueViolation
import io.modularmonolith.common.domain.Ok
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.matches
import io.modularmonolith.common.domain.maxLength
import io.modularmonolith.common.domain.notBlank
import io.modularmonolith.common.domain.validate
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.created
import io.modularmonolith.common.web.toReply
import io.modularmonolith.modules.catalog.database.CatalogDb
import io.modularmonolith.modules.catalog.domain.Category
import io.modularmonolith.modules.catalog.domain.CategoryErrors
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.uuid.Uuid

/** Letters, digits and hyphens: the format of a category slug and of a SKU. */
internal val CODE_FORMAT = Regex("[a-zA-Z0-9-]+")

class CreateCategory(private val db: CatalogDb, private val clock: Clock) {
    @Serializable
    data class Command(val slug: String = "", val name: String = "", val description: String = "")

    suspend fun handle(command: Command): Result<Uuid> {
        validate {
            field("Slug", command.slug).notBlank().maxLength(80)
                .matches(CODE_FORMAT, "must contain only letters, digits, or hyphens.")
            field("Name", command.name).notBlank().maxLength(120)
            field("Description", command.description).maxLength(500)
        }?.let { return it }

        return recoverUniqueViolation(CatalogDb.SLUG_INDEX, onViolation = { CategoryErrors.slugExists }) {
            db.transaction { create(command) }
        }
    }

    private suspend fun create(command: Command): Result<Uuid> {
        val category = Category.create(command.slug, command.name, command.description, clock.now())
        if (db.slugExists(category.slug)) return CategoryErrors.slugExists
        db.insert(category)
        return Ok(category.id)
    }
}

@Serializable
private class CategoryCreated(val categoryId: Uuid)

fun ApiRoutes.createCategory(useCase: CreateCategory) =
    post("/api/catalog/categories", permission = "catalog:modify") {
        useCase.handle(body()).toReply { id -> created("/api/catalog/categories/$id", CategoryCreated(id)) }
    }
