package io.modularmonolith.modules.users.domain

import io.modularmonolith.common.domain.Entity
import io.modularmonolith.common.domain.newId
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** An account. [passwordHash] is null for a user of an external identity provider. */
class User(
    val id: Uuid,
    val email: String,
    firstName: String,
    lastName: String,
    val passwordHash: String?,
    val identityId: String,
    isActive: Boolean,
    val createdAtUtc: Instant,
    roles: Set<Role>,
) : Entity() {
    var firstName = firstName
        private set
    var lastName = lastName
        private set
    var isActive = isActive
        private set
    var roles = roles
        private set

    /** Whether this account counts as one of the administrators that must not all disappear. */
    val isActiveAdministrator: Boolean get() = isActive && Role.Admin in roles

    /** Raises nothing, and returns false, when the names are already these. */
    fun updateProfile(firstName: String, lastName: String, now: Instant): Boolean {
        val first = firstName.trim()
        val last = lastName.trim()
        if (first == this.firstName && last == this.lastName) return false
        this.firstName = first
        this.lastName = last
        raise(UserProfileUpdatedDomainEvent(newId(), now, id, email, first, last))
        return true
    }

    fun setActive(isActive: Boolean) {
        this.isActive = isActive
    }

    fun setSingleRole(role: Role) {
        roles = setOf(role)
    }

    companion object {
        /** A local account: it is its own identity, so its tokens name its id. */
        fun register(
            email: String, firstName: String, lastName: String, passwordHash: String, role: Role, now: Instant,
        ): User {
            val id = newId()
            return create(id, email, firstName, lastName, passwordHash, id.toString(), role, now)
        }

        fun fromExternalIdentity(
            identityId: String, email: String, firstName: String, lastName: String, role: Role, now: Instant,
        ): User = create(newId(), email, firstName, lastName, null, identityId.trim(), role, now)

        /** The email as it is stored and looked up: case folded one character at a time, as .NET does. */
        fun normalizeEmail(email: String): String = buildString { email.trim().forEach { append(it.lowercaseChar()) } }

        private fun create(
            id: Uuid, email: String, firstName: String, lastName: String, passwordHash: String?, identityId: String,
            role: Role, now: Instant,
        ): User {
            val user = User(
                id, normalizeEmail(email), firstName.trim(), lastName.trim(), passwordHash, identityId,
                isActive = true, createdAtUtc = now, roles = setOf(role),
            )
            user.raise(UserRegisteredDomainEvent(newId(), now, id))
            return user
        }
    }
}
