package io.modularmonolith.modules.users.features

import io.modularmonolith.common.auth.PermissionCache
import io.modularmonolith.common.domain.Done
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.notEmpty
import io.modularmonolith.common.domain.notNull
import io.modularmonolith.common.domain.validate
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.toNoContent
import io.modularmonolith.modules.users.database.UsersDb
import io.modularmonolith.modules.users.domain.UserErrors
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

/** Deactivates a user, who can then neither sign in nor use a token they already have, or activates them again. */
class ChangeUserStatus(private val db: UsersDb, private val permissionCache: PermissionCache) {
    /** Nullable, because a request without the field must not deactivate anyone. */
    @Serializable
    data class Command(val isActive: Boolean? = null)

    suspend fun handle(userId: Uuid, command: Command): Result<Unit> {
        validate {
            field("UserId", userId).notEmpty()
            field("IsActive", command.isActive).notNull()
        }?.let { return it }
        val isActive = command.isActive == true

        return db.transaction {
            val otherAdministrators = db.lockOtherAdministrators(userId)
            val user = db.lockUser(userId) ?: return@transaction UserErrors.notFound(userId)
            if (!isActive && user.isActiveAdministrator && !otherAdministrators) {
                return@transaction UserErrors.lastAdministrator
            }
            user.setActive(isActive)
            db.updateStatus(user)
            db.afterCommit { permissionCache.invalidate(user.identityId) }
            Done
        }
    }
}

fun ApiRoutes.changeUserStatus(useCase: ChangeUserStatus) =
    put("/api/users/{id}/status", permission = "users:modify") {
        useCase.handle(uuid("id"), body()).toNoContent()
    }
