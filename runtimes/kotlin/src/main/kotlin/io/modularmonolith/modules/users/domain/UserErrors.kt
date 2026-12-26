package io.modularmonolith.modules.users.domain

import io.modularmonolith.common.domain.DomainError
import kotlin.uuid.Uuid

object UserErrors {
    fun notFound(userId: Uuid) =
        DomainError.NotFound("Users.NotFound", "The user with identifier '$userId' was not found.")

    val emailAlreadyInUse =
        DomainError.Conflict("Users.EmailAlreadyInUse", "The specified email address is already registered.")

    /** Somebody registered the configured email with another password. */
    val firstAdminEmailTaken = DomainError.Conflict(
        "Users.FirstAdminEmailTaken",
        "The first administrator's email is already registered with a different password.",
    )

    val invalidCredentials = DomainError.Problem("Users.InvalidCredentials", "Invalid email or password.")

    /** The change would leave nobody who can manage users. */
    val lastAdministrator =
        DomainError.Conflict("Users.LastAdministrator", "At least one active administrator must remain.")

    val deactivated = DomainError.Problem("Users.Deactivated", "This user account has been deactivated.")

    fun invalidRole(roleName: String) =
        DomainError.Problem("Users.InvalidRole", "The role '$roleName' is not recognized.")

    fun localAuthDisabled(action: String) = DomainError.Problem(
        "Users.LocalAuthDisabled",
        "Local password $action is disabled when Authentication:Mode is set to 'Oidc'. " +
            "Authenticate with the configured identity provider.",
    )
}
