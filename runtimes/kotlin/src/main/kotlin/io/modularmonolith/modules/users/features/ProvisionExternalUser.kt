package io.modularmonolith.modules.users.features

import io.modularmonolith.common.auth.ExternalIdentity
import io.modularmonolith.common.database.violatesUnique
import io.modularmonolith.common.domain.Ok
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.maxLength
import io.modularmonolith.common.domain.notBlank
import io.modularmonolith.common.domain.validate
import io.modularmonolith.modules.users.database.PermissionQueries
import io.modularmonolith.modules.users.database.UsersDb
import io.modularmonolith.modules.users.domain.Role
import io.modularmonolith.modules.users.domain.User
import io.modularmonolith.modules.users.domain.UserErrors
import kotlin.time.Clock
import kotlin.uuid.Uuid

/**
 * Finds or creates the account of a user that an external identity provider signed in. It matches on the identity
 * only, never on the email: that would hand an existing account to whoever can claim its address.
 */
class ProvisionExternalUser(
    private val db: UsersDb,
    private val permissions: PermissionQueries,
    private val clock: Clock,
) {
    /** An [ExternalIdentity.isFirstAdmin] one becomes Admin, but only while there is no administrator. */
    suspend fun handle(identity: ExternalIdentity): Result<Uuid> {
        validate {
            field("IdentityId", identity.identityId).notBlank().maxLength(128)
            field("Email", identity.email).notBlank().maxLength(256)
            field("FirstName", identity.firstName).notBlank().maxLength(100)
            field("LastName", identity.lastName).notBlank().maxLength(100)
        }?.let { return it }

        val identityId = identity.identityId.trim()
        val existing = db.userByIdentity(identityId)
        val role = if (identity.isFirstAdmin && !permissions.adminExists()) Role.Admin else Role.Customer
        if (existing != null) {
            if (role == Role.Admin) db.promoteToAdministrator(existing.id)
            return Ok(existing.id)
        }

        val user = User.fromExternalIdentity(
            identityId, identity.email, identity.firstName, identity.lastName, role, clock.now(),
        )
        return try {
            db.transaction { db.insert(user) }
            Ok(user.id)
        } catch (failure: Exception) {
            if (!failure.violatesUnique(UsersDb.IDENTITY_INDEX) && !failure.violatesUnique(UsersDb.EMAIL_INDEX)) {
                throw failure
            }
            // A concurrent first sign-in of this identity created it, or another account has the email.
            db.userByIdentity(identityId)?.let { Ok(it.id) } ?: UserErrors.emailAlreadyInUse
        }
    }
}
