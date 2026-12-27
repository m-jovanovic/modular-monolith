package io.modularmonolith.modules.users.database

import io.modularmonolith.common.database.Database
import io.modularmonolith.common.database.PagedList
import io.modularmonolith.common.database.Paging
import io.modularmonolith.common.database.Row
import io.modularmonolith.common.database.SqlFilters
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
    class Credentials(val id: Uuid, val passwordHash: String)
    class LoginProfile(val user: UserResponse, val identityId: String, val permissions: List<String>)

    suspend fun credentials(email: String): Credentials? = database.queryOne(
        "SELECT id, password_hash FROM users.users WHERE email = ? AND password_hash IS NOT NULL",
        email,
    ) { Credentials(it.uuid("id"), it.string("password_hash")) }

    /** One snapshot after password verification, including active users without any grants. */
    suspend fun loginProfile(verified: Credentials): LoginProfile? = database.queryOne(
        """
        SELECT $COLUMNS, u.identity_id,
               (SELECT string_agg(DISTINCT rp.permission_code, ',') FROM users.user_roles ur
                JOIN users.role_permissions rp ON rp.role_name = ur.role_name WHERE ur.user_id = u.id) AS permissions
        FROM users.users u WHERE u.id = ? AND u.password_hash = ?
        """,
        verified.id, verified.passwordHash,
    ) { LoginProfile(toResponse(it), it.string("identity_id"), it.stringOrNull("permissions")?.split(',')?.sorted().orEmpty()) }

    suspend fun user(id: Uuid): UserResponse? = database.queryOne(
        "SELECT $COLUMNS FROM users.users u WHERE u.id = ?", id, map = ::toResponse,
    )

    /**
     * The count and the page in one statement, so they come from one snapshot. A page past the end still returns the
     * count, in a row without a user.
     */
    suspend fun users(
        paging: Paging, search: String? = null, role: String? = null, status: String? = null,
    ): PagedList<UserResponse> {
        val filters = SqlFilters()
        if (search != null) {
            filters.add("(u.first_name || ' ' || u.last_name || ' ' || u.email) COLLATE pg_c_utf8 ILIKE ?", "%$search%")
        }
        if (role != null) filters.add("u.id IN (SELECT user_id FROM users.user_roles WHERE role_name = ?)", role)
        if (status != null) filters.add("(CASE WHEN u.is_active THEN 'Active' ELSE 'Deactivated' END) = ?", status)
        var totalCount = 0
        val users = database.query(
            """
            SELECT t.total_count, p.*
            FROM (SELECT COUNT(*)::int AS total_count FROM users.users u${filters.where}) t
            LEFT JOIN (
                SELECT $COLUMNS FROM users.users u${filters.where}
                ORDER BY u.created_at_utc DESC, u.id DESC LIMIT ? OFFSET ?
            ) p ON true
            ORDER BY p.created_at_utc DESC, p.id DESC
            """,
            *filters.args.toTypedArray(), *filters.args.toTypedArray(), paging.pageSize, paging.offset,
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
