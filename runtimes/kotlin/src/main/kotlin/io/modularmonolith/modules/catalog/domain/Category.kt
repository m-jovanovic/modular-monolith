package io.modularmonolith.modules.catalog.domain

import io.modularmonolith.common.domain.DomainError
import io.modularmonolith.common.domain.Entity
import io.modularmonolith.common.domain.newId
import kotlin.time.Instant
import kotlin.uuid.Uuid

class Category(
    val id: Uuid,
    val slug: String,
    val name: String,
    val description: String,
    val createdAtUtc: Instant,
) : Entity() {
    companion object {
        fun create(slug: String, name: String, description: String, now: Instant) =
            Category(newId(), normalizeSlug(slug), name.trim(), description.trim(), now)

        /** Slugs are unique whatever their case. */
        fun normalizeSlug(slug: String): String = slug.trim().lowercase()
    }
}

object CategoryErrors {
    val slugExists = DomainError.Conflict("Catalog.CategorySlugExists", "A category with the same slug already exists.")

    fun notFound(id: Uuid) = DomainError.NotFound("Catalog.CategoryNotFound", "Category '$id' was not found.")
}
