package io.modularmonolith.common.auth

import kotlin.uuid.Uuid

/** The caller of a protected endpoint. [permissions] come from the Users module, never from the token. */
class AuthenticatedUser(
    val userId: Uuid,
    val identityId: String,
    val email: String,
    val permissions: Set<String>,
)

class UserPermissions(val userId: Uuid, val permissions: Set<String>)

/** A user that the external identity provider signed in. A [isFirstAdmin] one becomes an administrator. */
class ExternalIdentity(
    val identityId: String,
    val email: String,
    val firstName: String,
    val lastName: String,
    val isFirstAdmin: Boolean,
)

/** Answers who may do what. The Users module implements it, so no other module knows how permissions are stored. */
interface PermissionService {
    /** Null when no user has this identity. */
    suspend fun permissionsOf(identityId: String): UserPermissions?

    suspend fun adminExists(): Boolean

    /** Finds or creates the user of an external identity. Null when that is not possible. */
    suspend fun provisionExternalUser(identity: ExternalIdentity): UserPermissions?
}
