package io.modularmonolith.modules.users.features

import io.modularmonolith.modules.users.database.UsersDb
import io.modularmonolith.modules.users.domain.Role
import kotlin.uuid.Uuid

/** Replaces an active user's roles with Admin, under the row lock. A deactivated account is left as it is. */
internal suspend fun UsersDb.promoteToAdministrator(userId: Uuid) = transaction {
    val user = lockUser(userId)
    if (user != null && user.isActive) {
        user.setSingleRole(Role.Admin)
        replaceRoles(user)
    }
}
