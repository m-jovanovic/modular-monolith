package io.modularmonolith.modules.users.database

import io.modularmonolith.common.database.Database
import io.modularmonolith.common.database.Row
import io.modularmonolith.common.outbox.Outbox
import io.modularmonolith.modules.users.domain.Role
import io.modularmonolith.modules.users.domain.User
import kotlin.uuid.Uuid

/** Reads and writes users. Every write that raises events also saves them. */
class UsersDb(private val database: Database, private val outbox: Outbox) {
    suspend fun <T> transaction(block: suspend () -> T): T = database.transaction(block)

    suspend fun afterCommit(action: () -> Unit) = database.afterCommit(action)

    suspend fun emailExists(email: String): Boolean =
        database.isTrue("SELECT EXISTS (SELECT 1 FROM users.users WHERE email = ?)", email)

    suspend fun userByEmail(email: String): User? =
        database.queryOne("SELECT $COLUMNS FROM users.users WHERE email = ?", email, map = ::toRecord)?.load()

    suspend fun userByIdentity(identityId: String): User? =
        database.queryOne("SELECT $COLUMNS FROM users.users WHERE identity_id = ?", identityId, map = ::toRecord)?.load()

    /**
     * Locks the row until the transaction ends. The roles are read by a second statement: a joined read that waited
     * for the lock would return the roles of its older snapshot, and writing those back would undo a role change.
     */
    suspend fun lockUser(id: Uuid): User? =
        database.queryOne("SELECT $COLUMNS FROM users.users WHERE id = ? FOR UPDATE", id, map = ::toRecord)?.load()

    /**
     * Locks every active administrator and tells whether one besides [userId] remains. Call it before [lockUser]:
     * every caller then locks in the same order, so two administrators who remove each other run one after the other.
     */
    suspend fun lockOtherAdministrators(userId: Uuid): Boolean = database.query(
        """
        SELECT u.id FROM users.users u
        JOIN users.user_roles ur ON ur.user_id = u.id
        WHERE ur.role_name = 'Admin' AND u.is_active
        ORDER BY u.id FOR UPDATE
        """,
    ) { it.uuid("id") }.any { it != userId }

    suspend fun insert(user: User) = with(user) {
        database.execute(
            """
            INSERT INTO users.users (id, email, first_name, last_name, password_hash, identity_id, is_active,
                                     created_at_utc)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """,
            id, email, firstName, lastName, passwordHash, identityId, isActive, createdAtUtc,
        )
        insertRoles(this)
        outbox.saveEvents(this)
    }

    suspend fun updateProfile(user: User) = with(user) {
        database.execute("UPDATE users.users SET first_name = ?, last_name = ? WHERE id = ?", firstName, lastName, id)
        outbox.saveEvents(this)
    }

    suspend fun updateStatus(user: User) {
        database.execute("UPDATE users.users SET is_active = ? WHERE id = ?", user.isActive, user.id)
    }

    suspend fun replaceRoles(user: User) {
        database.execute("DELETE FROM users.user_roles WHERE user_id = ?", user.id)
        insertRoles(user)
    }

    private suspend fun insertRoles(user: User) = database.executeBatch(
        "INSERT INTO users.user_roles (user_id, role_name) VALUES (?, ?)",
        user.roles.map { listOf(user.id, it) },
    )

    private class Record(val id: Uuid, val toUser: (Set<Role>) -> User)

    private suspend fun Record.load(): User {
        val roles = database.query("SELECT role_name FROM users.user_roles WHERE user_id = ?", id) {
            Role.fromName(it.string("role_name"))
        }
        return toUser(roles.filterNotNull().toSet())
    }

    private fun toRecord(row: Row): Record {
        val id = row.uuid("id")
        val email = row.string("email")
        val firstName = row.string("first_name")
        val lastName = row.string("last_name")
        val passwordHash = row.stringOrNull("password_hash")
        val identityId = row.string("identity_id")
        val isActive = row.boolean("is_active")
        val createdAtUtc = row.instant("created_at_utc")
        return Record(id) {
            User(id, email, firstName, lastName, passwordHash, identityId, isActive, createdAtUtc, it)
        }
    }

    companion object {
        const val EMAIL_INDEX = "ix_users_email"
        const val IDENTITY_INDEX = "ix_users_identity_id"
        private const val COLUMNS =
            "id, email, first_name, last_name, password_hash, identity_id, is_active, created_at_utc"
    }
}
