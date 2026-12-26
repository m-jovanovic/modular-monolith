package io.modularmonolith.modules.users.features

import io.modularmonolith.common.auth.PermissionCache
import io.modularmonolith.common.domain.Done
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.maxLength
import io.modularmonolith.common.domain.notBlank
import io.modularmonolith.common.domain.notEmpty
import io.modularmonolith.common.domain.validate
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.toNoContent
import io.modularmonolith.modules.users.database.UsersDb
import io.modularmonolith.modules.users.domain.Role
import io.modularmonolith.modules.users.domain.UserErrors
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

class ChangeUserRole(private val db: UsersDb, private val permissionCache: PermissionCache) {
    @Serializable
    data class Command(val roleName: String = "")

    suspend fun handle(userId: Uuid, command: Command): Result<Unit> {
        validate {
            field("UserId", userId).notEmpty()
            field("RoleName", command.roleName).notBlank().maxLength(50)
        }?.let { return it }
        val role = Role.fromName(command.roleName.trim()) ?: return UserErrors.invalidRole(command.roleName)

        return db.transaction {
            val otherAdministrators = db.lockOtherAdministrators(userId)
            val user = db.lockUser(userId) ?: return@transaction UserErrors.notFound(userId)
            if (role != Role.Admin && user.isActiveAdministrator && !otherAdministrators) {
                return@transaction UserErrors.lastAdministrator
            }
            user.setSingleRole(role)
            db.replaceRoles(user)
            db.afterCommit { permissionCache.invalidate(user.identityId) }
            Done
        }
    }
}

fun ApiRoutes.changeUserRole(useCase: ChangeUserRole) =
    put("/api/users/{id}/role", permission = "users:modify") {
        useCase.handle(uuid("id"), body()).toNoContent()
    }
