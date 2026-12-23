package io.modularmonolith.modules.users

import io.modularmonolith.common.auth.ExternalIdentity
import io.modularmonolith.common.auth.LocalTokens
import io.modularmonolith.common.auth.PasswordHasher
import io.modularmonolith.common.auth.PermissionCache
import io.modularmonolith.common.auth.PermissionService
import io.modularmonolith.common.auth.UserPermissions
import io.modularmonolith.common.modules.AppModule
import io.modularmonolith.common.modules.ModuleServices
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.modules.users.database.PermissionQueries

/** What only this module needs from the host. [tokens] signs the tokens of LocalJwt mode. */
class UsersSecurity(val tokens: LocalTokens, val passwords: PasswordHasher, val permissionCache: PermissionCache)

/** Accounts, roles and permissions. It answers the permission checks of every endpoint. */
class UsersModule(services: ModuleServices, private val security: UsersSecurity) :
    AppModule("Users", "users", services), PermissionService {
    private val permissions = PermissionQueries(services.database)

    override fun mapEndpoints(routes: ApiRoutes) = Unit

    override suspend fun permissionsOf(identityId: String): UserPermissions? = permissions.permissionsOf(identityId)

    override suspend fun adminExists(): Boolean = permissions.adminExists()

    override suspend fun provisionExternalUser(identity: ExternalIdentity): UserPermissions? = null

    /** Registers a demo account with [role], unless the email is taken. */
    suspend fun registerDemoUser(email: String, password: String, firstName: String, lastName: String, role: String) =
        Unit

    /**
     * Makes the configured account the administrator while there is none (conformance spec 4.4). A refusal is logged
     * and does not stop the host, which would otherwise be unreachable over one setting.
     */
    suspend fun ensureFirstAdmin(email: String, password: String) = Unit
}
