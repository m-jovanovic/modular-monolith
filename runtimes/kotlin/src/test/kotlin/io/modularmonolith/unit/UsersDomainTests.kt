package io.modularmonolith.unit

import io.modularmonolith.modules.users.domain.Role
import io.modularmonolith.modules.users.domain.User
import io.modularmonolith.modules.users.domain.UserProfileUpdatedDomainEvent
import io.modularmonolith.modules.users.domain.UserRegisteredDomainEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class UsersDomainTests {
    private val now = Instant.parse("2026-01-02T03:04:05Z")

    private fun user(role: Role = Role.Customer) =
        User.register("  Ada@Example.COM ", " Ada ", " Lovelace ", "hash", role, now)

    @Test
    fun `registration normalizes the account and raises the event`() {
        val user = user()
        assertEquals("ada@example.com", user.email)
        assertEquals("Ada" to "Lovelace", user.firstName to user.lastName)
        assertEquals(user.id.toString(), user.identityId)
        assertEquals(setOf(Role.Customer), user.roles)
        assertTrue(user.isActive)
        val event = assertIs<UserRegisteredDomainEvent>(user.takeDomainEvents().single())
        assertEquals(user.id to now, event.userId to event.occurredOnUtc)
    }

    @Test
    fun `an external user has no password and keeps the identity it signed in with`() {
        val user = User.fromExternalIdentity(" oidc:abc ", "A@x.io", "A", "B", Role.Admin, now)
        assertNull(user.passwordHash)
        assertEquals("oidc:abc", user.identityId)
        assertIs<UserRegisteredDomainEvent>(user.takeDomainEvents().single())
    }

    @Test
    fun `a profile update raises an event only when a name changes`() {
        val user = user()
        user.takeDomainEvents()
        assertFalse(user.updateProfile("Ada ", " Lovelace", now))
        assertTrue(user.takeDomainEvents().isEmpty())
        assertTrue(user.updateProfile("Augusta", "King", now))
        val event = assertIs<UserProfileUpdatedDomainEvent>(user.takeDomainEvents().single())
        assertEquals(listOf("ada@example.com", "Augusta", "King"), listOf(event.email, event.firstName, event.lastName))
    }

    @Test
    fun `only an active admin counts as an administrator`() {
        val user = user(Role.Admin)
        assertTrue(user.isActiveAdministrator)
        user.setActive(false)
        assertFalse(user.isActiveAdministrator)
        user.setActive(true)
        user.setSingleRole(Role.CatalogManager)
        assertFalse(user.isActiveAdministrator)
    }

    @Test
    fun `role names are exact and emails are folded character by character`() {
        assertEquals(Role.WarehouseOperator, Role.fromName("WarehouseOperator"))
        assertNull(Role.fromName("admin"))
        // Full case mapping would turn one letter into two and no longer match what .NET stores.
        assertEquals("i@x.io", User.normalizeEmail("\u0130@X.io"))
    }
}
