package io.modularmonolith.integration

import io.modularmonolith.common.database.recoverUniqueViolation
import io.modularmonolith.common.database.textArray
import io.modularmonolith.common.database.uuidArray
import io.modularmonolith.common.domain.DomainError
import io.modularmonolith.common.domain.Money
import io.modularmonolith.common.domain.newId
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

@NeedsPostgres
class KernelDatabaseTests {
    private val test = TestDatabase()
    private val database = test.database

    private enum class Colour { Red }

    init {
        runBlocking {
            database.executeScript(
                "CREATE SCHEMA k; CREATE TABLE k.t (id int, name text, at timestamptz, price numeric(18,2), " +
                    "ref uuid, flag boolean, big bigint); CREATE UNIQUE INDEX ix_k ON k.t (id)",
            )
        }
    }

    @AfterTest
    fun close() = test.close()

    private suspend fun count() = database.query("SELECT COUNT(*)::int AS n FROM k.t") { it.int("n") }.single()

    private suspend fun insert(id: Int) = database.execute("INSERT INTO k.t (id) VALUES (?)", id)

    @Test
    fun `binds and reads the types of the domain`() = runBlocking {
        val at = Instant.parse("2026-01-02T03:04:05.123456Z")
        val ref = newId()
        database.execute(
            "INSERT INTO k.t VALUES (?, ?, ?, ?, ?, ?, ?)", 1, Colour.Red, at, Money.of("2.50"), ref, true, 5L,
        )
        database.executeBatch("INSERT INTO k.t (id) VALUES (?)", listOf(listOf(2), listOf(3)))
        database.executeBatch("INSERT INTO k.t (id) VALUES (?)", emptyList())
        database.query("SELECT * FROM k.t WHERE id = 1") { row ->
            assertEquals("Red", row.string("name"))
            assertEquals(at, row.instant("at"))
            assertEquals(Money.of("2.5"), row.money("price"))
            assertEquals(ref, row.uuid("ref"))
            assertTrue(row.boolean("flag"))
            assertEquals(5L, row.long("big"))
        }
        database.query("SELECT * FROM k.t WHERE id = 2") { row ->
            assertNull(row.uuidOrNull("ref"))
            assertNull(row.instantOrNull("at"))
            assertNull(row.stringOrNull("name"))
            for (read in listOf({ row.uuid("ref") }, { row.instant("at") }, { row.money("price") }, { row.long("big") })) {
                assertContains(assertFailsWith<IllegalStateException> { read() }.message.orEmpty(), "is NULL")
            }
            assertFailsWith<IllegalStateException> { row.boolean("flag") }
            assertFailsWith<IllegalStateException> { row.string("name") }
        }
        assertEquals(1, database.query("SELECT 1 FROM k.t WHERE ref = ANY(?)", uuidArray(listOf(ref))) { }.size)
        assertEquals(1, database.query("SELECT 1 FROM k.t WHERE name = ANY(?)", textArray(listOf("Red"))) { }.size)
        assertEquals(0, database.execute("SELECT 1"))
        assertNull(database.queryOne("SELECT id FROM k.t WHERE id = 99") { it.int("id") })
        assertFalse(database.isTrue("SELECT 1 WHERE false"))
    }

    @Test
    fun `commits a returned error, rolls back an exception and joins an outer transaction`() = runBlocking {
        val committed = mutableListOf<String>()
        database.transaction {
            insert(1)
            database.transaction { database.afterCommit { committed += "inner" } }
            assertTrue(committed.isEmpty(), "not before the outer commit")
            DomainError.Problem("c", "d")
        }
        assertEquals(1, count())
        assertEquals(listOf("inner"), committed)

        assertFailsWith<IllegalArgumentException> {
            database.transaction {
                database.transaction { insert(2) }
                database.afterCommit { committed += "never" }
                throw IllegalArgumentException()
            }
        }
        assertEquals(1, count())
        database.afterCommit { committed += "now" }
        assertEquals(listOf("inner", "now"), committed)
    }

    @Test
    fun `work outside the transaction commits on its own`() = runBlocking {
        assertFailsWith<IllegalArgumentException> {
            database.transaction {
                insert(1)
                database.outsideTransaction { insert(2) }
                throw IllegalArgumentException()
            }
        }
        assertEquals(listOf(2), database.query("SELECT id FROM k.t") { it.int("id") })
    }

    @Test
    fun `an advisory lock excludes others until the transaction ends`() = runBlocking {
        assertFailsWith<IllegalStateException> { database.advisoryLock("k") }
        val inside = AtomicInteger()
        List(8) {
            async {
                database.transaction {
                    database.advisoryLock("k")
                    assertEquals(1, inside.incrementAndGet())
                    delay(5.milliseconds)
                    inside.decrementAndGet()
                }
            }
        }.awaitAll()
        Unit
    }

    @Test
    fun `serves more callers than the pool has connections`() = runBlocking {
        val calls = List(database.poolSize * 3) {
            async { database.transaction { database.query("SELECT pg_sleep(0.01)") { } } }
        }
        assertEquals(database.poolSize * 3, calls.awaitAll().size)
    }

    @Test
    fun `turns the violation of one unique index into an answer`() = runBlocking {
        insert(1)
        assertEquals("taken", recoverUniqueViolation("ix_k", onViolation = { "taken" }) { insert(1).toString() })
        assertFailsWith<java.sql.SQLException> {
            recoverUniqueViolation("ix_other", onViolation = { "taken" }) { insert(1).toString() }
        }
        Unit
    }
}
