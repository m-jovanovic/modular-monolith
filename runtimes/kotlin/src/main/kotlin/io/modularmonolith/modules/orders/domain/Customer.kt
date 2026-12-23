package io.modularmonolith.modules.orders.domain

import kotlin.time.Instant
import kotlin.uuid.Uuid

/** The copy of a user's profile that this module keeps, so placing an order does not ask the Users module. */
@ConsistentCopyVisibility
data class Customer private constructor(
    val id: Uuid,
    val email: String,
    val firstName: String,
    val lastName: String,
    val createdAtUtc: Instant,
    /**
     * When the Users event with this profile occurred. Null for the fallback that a first order writes, so every Users
     * event replaces it.
     */
    val profileUpdatedAtUtc: Instant?,
) {
    val fullName: String get() = "$firstName $lastName".trim()

    companion object {
        /** The width of `first_name`, which holds the whole name of a fallback customer. */
        private const val MAX_FALLBACK_NAME = 100

        fun fromProfile(
            id: Uuid, email: String, firstName: String, lastName: String, createdAtUtc: Instant,
            profileUpdatedAtUtc: Instant?,
        ) = Customer(id, email.trim().lowercase(), firstName.trim(), lastName.trim(), createdAtUtc, profileUpdatedAtUtc)

        /** For an order that arrives before the event about its customer. */
        fun fallback(id: Uuid, email: String, recipientName: String, now: Instant): Customer {
            val name = recipientName.trim().ifEmpty { email.trim().substringBefore('@') }
            return fromProfile(id, email, name.takeCodePoints(MAX_FALLBACK_NAME), "", now, profileUpdatedAtUtc = null)
        }

        /** Never cuts a surrogate pair in half, unlike `take`. */
        private fun String.takeCodePoints(count: Int): String =
            if (codePointCount(0, length) <= count) this else substring(0, offsetByCodePoints(0, count))
    }
}
