package io.modularmonolith.modules.users.database

import io.modularmonolith.common.database.Database
import io.modularmonolith.common.database.PagedList
import io.modularmonolith.common.database.Paging
import io.modularmonolith.common.database.Row
import kotlinx.serialization.Serializable
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** A user as the API returns it; [roles] are sorted by name. */
@Serializable
data class UserResponse(
    val id: Uuid,
    val email: String,
    val firstName: String,
    val lastName: String,
    val isActive: Boolean,
    val createdAtUtc: Instant,
    val roles: List<String>,
)

class UserQueries(private val database: Database) {
    suspend fun user(id: Uuid): UserResponse? = database.queryOne(
        "SELECT $COLUMNS FROM users.users u WHERE u.id = ?", id, map = ::toResponse,
    )

    /**
     * The count and the page in one statement, so they come from one snapshot. A page past the end still returns the
     * count, in a row without a user.
     */
    suspend fun users(paging: Paging): PagedList<UserResponse> {
        var totalCount = 0
        val users = database.query(
            """
            SELECT t.total_count, p.*
            FROM (SELECT COUNT(*)::int AS total_count FROM users.users) t
            LEFT JOIN (
                SELECT $COLUMNS FROM users.users u ORDER BY u.created_at_utc DESC, u.id DESC LIMIT ? OFFSET ?
            ) p ON true
            ORDER BY p.created_at_utc DESC, p.id DESC
            """,
            paging.pageSize, paging.offset,
        ) { row ->
            totalCount = row.int("total_count")
            row.uuidOrNull("id")?.let { toResponse(row) }
        }
        return PagedList(users.filterNotNull(), paging, totalCount)
    }

    private fun toResponse(row: Row) = UserResponse(
        id = row.uuid("id"),
        email = row.string("email"),
        firstName = row.string("first_name"),
        lastName = row.string("last_name"),
        isActive = row.boolean("is_active"),
        createdAtUtc = row.instant("created_at_utc"),
        roles = row.stringOrNull("roles")?.split(',')?.sorted().orEmpty(),
    )

    private companion object {
        const val COLUMNS = """u.id, u.email, u.first_name, u.last_name, u.is_active, u.created_at_utc,
               (SELECT string_agg(r.role_name, ',') FROM users.user_roles r WHERE r.user_id = u.id) AS roles"""
    }
}
