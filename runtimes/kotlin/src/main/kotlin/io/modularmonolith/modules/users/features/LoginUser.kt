package io.modularmonolith.modules.users.features

import io.modularmonolith.common.auth.LocalTokens
import io.modularmonolith.common.domain.Ok
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.email
import io.modularmonolith.common.domain.notBlank
import io.modularmonolith.common.domain.validate
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.problem
import io.modularmonolith.common.web.toReply
import io.modularmonolith.modules.users.database.UserQueries
import io.modularmonolith.modules.users.domain.Role
import io.modularmonolith.modules.users.domain.User
import io.modularmonolith.modules.users.domain.UserErrors
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

class LoginUser(
    private val queries: UserQueries,
    private val tokens: LocalTokens,
    private val verifyPassword: suspend (String, String?) -> Boolean,
) {
    @Serializable
    data class Command(val email: String = "", val password: String = "")

    @Serializable
    data class Response(
        val accessToken: String,
        val userId: Uuid,
        val email: String,
        val firstName: String,
        val lastName: String,
        val roles: List<String>,
        val permissions: List<String>,
    )

    suspend fun handle(command: Command): Result<Response> {
        validate {
            field("Email", command.email).notBlank().email()
            field("Password", command.password).notBlank()
        }?.let { return it }

        val credentials = queries.credentials(User.normalizeEmail(command.email))
        if (!verifyPassword(command.password, credentials?.passwordHash) || credentials == null) {
            return UserErrors.invalidCredentials
        }
        val profile = queries.loginProfile(credentials) ?: return UserErrors.invalidCredentials
        val user = profile.user
        if (!user.isActive) return UserErrors.deactivated

        val roles = user.roles.filter { Role.fromName(it) != null }
        return Ok(
            Response(
                accessToken = tokens.create(user.id, profile.identityId, user.email, roles),
                userId = user.id,
                email = user.email,
                firstName = user.firstName,
                lastName = user.lastName,
                roles = roles,
                permissions = profile.permissions,
            ),
        )
    }
}

fun ApiRoutes.loginUser(useCase: LoginUser, isOidc: Boolean) = postSignIn("/api/users/login") {
    val command = body<LoginUser.Command>()
    if (isOidc) problem(UserErrors.localAuthDisabled("login")) else useCase.handle(command).toReply()
}
