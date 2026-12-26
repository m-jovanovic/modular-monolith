package io.modularmonolith.modules.users.features

import io.modularmonolith.common.auth.PasswordHasher
import io.modularmonolith.common.domain.DomainError
import io.modularmonolith.common.domain.Ok
import io.modularmonolith.common.domain.Result
import io.modularmonolith.modules.users.database.PermissionQueries
import io.modularmonolith.modules.users.database.UsersDb
import io.modularmonolith.modules.users.domain.Role
import io.modularmonolith.modules.users.domain.User
import io.modularmonolith.modules.users.domain.UserErrors
import org.slf4j.LoggerFactory

/**
 * Gives an installation its first administrator (conformance spec 4.4). It does nothing once any active user has the
 * Admin role, so the configuration can stay in place.
 */
class CreateFirstAdmin(
    private val db: UsersDb,
    private val permissions: PermissionQueries,
    private val registerUser: RegisterUser,
    private val passwords: PasswordHasher,
) {
    /** True when it created or promoted the administrator, false when there already is one. */
    suspend fun handle(email: String, password: String): Result<Boolean> {
        if (permissions.adminExists()) return Ok(false)

        val command = RegisterUser.Command(email, password, "First", "Administrator")
        val registered = registerUser.handle(command, Role.Admin)
        if (registered is Ok) return Ok(true)
        if (registered != UserErrors.emailAlreadyInUse) return registered as DomainError

        // Registration is open and emails are not verified, so the email alone proves nothing. Only an account that
        // also has the configured password belongs to the operator.
        val user = db.userByEmail(User.normalizeEmail(email))
        val passwordHash = user?.passwordHash
        if (user == null || !user.isActive || passwordHash == null || !passwords.verify(password, passwordHash)) {
            return UserErrors.firstAdminEmailTaken
        }
        db.promoteToAdministrator(user.id)
        return Ok(true)
    }

    /** Runs at startup. A refusal is logged and does not stop the host, which would otherwise be unreachable. */
    suspend fun ensure(email: String, password: String) {
        when (val result = handle(email, password)) {
            is Ok -> if (result.value) {
                log.info("Created the first administrator. FirstAdmin__Password can now be removed.")
            }
            // Codes only for a validation failure, and never the email or the password.
            is DomainError.Validation ->
                log.error("The first administrator was not created: {}", result.errors.map { it.code })
            is DomainError ->
                log.error("The first administrator was not created: {}: {}", result.code, result.description)
        }
    }

    private companion object {
        val log = LoggerFactory.getLogger(CreateFirstAdmin::class.java)
    }
}
