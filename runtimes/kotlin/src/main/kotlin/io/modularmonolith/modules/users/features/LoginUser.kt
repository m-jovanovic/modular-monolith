package io.modularmonolith.modules.users.features

import io.modularmonolith.common.auth.LocalTokens
import io.modularmonolith.common.auth.PasswordHasher
import io.modularmonolith.common.domain.Ok
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.email
import io.modularmonolith.common.domain.notBlank
import io.modularmonolith.common.domain.validate
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.problem
import io.modularmonolith.common.web.toReply
import io.modularmonolith.modules.users.database.PermissionQueries
import io.modularmonolith.modules.users.database.UsersDb
import io.modularmonolith.modules.users.domain.User
import io.modularmonolith.modules.users.domain.UserErrors
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

class LoginUser(
    private val db: UsersDb,
    private val permissions: PermissionQueries,
    private val passwords: PasswordHasher,
    private val tokens: LocalTokens,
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

        val user = db.userByEmail(User.normalizeEmail(command.email))
        val passwordHash = user?.passwordHash?.ifBlank { null }
        if (user == null || passwordHash == null) {
            // As slow as a wrong password, so the time does not tell which emails are registered.
            passwords.verifyNothing(command.password)
            return UserErrors.invalidCredentials
        }
        if (!passwords.verify(command.password, passwordHash)) return UserErrors.invalidCredentials
        if (!user.isActive) return UserErrors.deactivated

        val roles = user.roles.map { it.name }.sorted()
        return Ok(
            Response(
                accessToken = tokens.create(user.id, user.identityId, user.email, roles),
                userId = user.id,
                email = user.email,
                firstName = user.firstName,
                lastName = user.lastName,
                roles = roles,
                permissions = permissions.permissionsOf(user.identityId)?.permissions.orEmpty().sorted(),
            ),
        )
    }
}

fun ApiRoutes.loginUser(useCase: LoginUser, isOidc: Boolean) = postSignIn("/api/users/login") {
    val command = body<LoginUser.Command>()
    if (isOidc) problem(UserErrors.localAuthDisabled("login")) else useCase.handle(command).toReply()
}
