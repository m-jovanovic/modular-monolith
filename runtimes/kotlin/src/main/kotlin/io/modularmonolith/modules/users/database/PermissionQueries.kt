package io.modularmonolith.modules.users.database

import io.modularmonolith.common.auth.UserPermissions
import io.modularmonolith.common.database.Database

class PermissionQueries(private val database: Database) {
    /** The permissions of an active user's roles, or null when there is no active user with this identity. */
    suspend fun permissionsOf(identityId: String): UserPermissions? {
        val rows = database.query(
            """
            SELECT DISTINCT u.id, rp.permission_code
            FROM users.users u
            JOIN users.user_roles ur ON ur.user_id = u.id
            JOIN users.role_permissions rp ON rp.role_name = ur.role_name
            WHERE u.identity_id = ? AND u.is_active
            """,
            identityId,
        ) { it.uuid("id") to it.string("permission_code") }
        val userId = rows.firstOrNull()?.first ?: return null
        return UserPermissions(userId, rows.mapTo(mutableSetOf()) { it.second })
    }

    suspend fun adminExists(): Boolean = database.isTrue(
        """
        SELECT EXISTS (
            SELECT 1 FROM users.user_roles r JOIN users.users u ON u.id = r.user_id
            WHERE r.role_name = 'Admin' AND u.is_active
        )
        """,
    )
}
