package io.modularmonolith.common.auth

import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Keeps each user's permissions for one minute, so a request does not cost a query. Call [invalidate] after a role
 * change commits; other instances see the change when their entry expires.
 */
class PermissionCache(
    private val lifetime: Duration = 1.minutes,
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
) {
    private class Entry(val permissions: UserPermissions, val expiresAt: TimeMark)

    private val entries = ConcurrentHashMap<String, Entry>()
    private var invalidations = 0L

    /** The cached permissions, or those that [load] returns. A null result is not cached. */
    suspend fun getOrLoad(identityId: String, load: suspend () -> UserPermissions?): UserPermissions? {
        entries[identityId]?.takeUnless { it.expiresAt.hasPassedNow() }?.let { return it.permissions }
        val before = synchronized(this) { invalidations }
        val loaded = load() ?: return null
        synchronized(this) {
            // A role change during the load may mean that these permissions are already old.
            if (invalidations == before) {
                if (entries.size >= MAX_ENTRIES) entries.values.removeIf { it.expiresAt.hasPassedNow() }
                entries[identityId] = Entry(loaded, timeSource.markNow() + lifetime)
            }
        }
        return loaded
    }

    @Synchronized
    fun invalidate(identityId: String) {
        entries.remove(identityId)
        invalidations++
    }

    private companion object {
        const val MAX_ENTRIES = 10_000
    }
}
