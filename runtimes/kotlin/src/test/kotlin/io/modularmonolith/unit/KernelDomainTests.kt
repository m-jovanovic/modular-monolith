package io.modularmonolith.unit

import io.modularmonolith.common.database.PagedList
import io.modularmonolith.common.database.Paging
import io.modularmonolith.common.database.SqlFilters
import io.modularmonolith.common.database.qualified
import io.modularmonolith.common.database.violatesUnique
import io.modularmonolith.common.domain.DomainError
import io.modularmonolith.common.domain.Money
import io.modularmonolith.common.domain.Ok
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.atLeast
import io.modularmonolith.common.domain.atMost
import io.modularmonolith.common.domain.between
import io.modularmonolith.common.domain.email
import io.modularmonolith.common.domain.exactLength
import io.modularmonolith.common.domain.getOrElse
import io.modularmonolith.common.domain.greaterThan
import io.modularmonolith.common.domain.matches
import io.modularmonolith.common.domain.maxCodePoints
import io.modularmonolith.common.domain.maxLength
import io.modularmonolith.common.domain.minLength
import io.modularmonolith.common.domain.newId
import io.modularmonolith.common.domain.notBlank
import io.modularmonolith.common.domain.notEmpty
import io.modularmonolith.common.domain.notNull
import io.modularmonolith.common.domain.price
import io.modularmonolith.common.domain.validate
import io.modularmonolith.common.eventbus.topicOf
import io.modularmonolith.common.json.AppJson
import io.modularmonolith.common.web.HttpProblems
import io.modularmonolith.common.web.problem
import kotlinx.serialization.SerializationException
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class KernelDomainTests {
    private val none: Any? = null

    @Test
    fun `validation reports the first failing rule of every field`() {
        val error = validate {
            field("Name", " ").notBlank().minLength(2)
            field("Id", Uuid.NIL).notEmpty()
            field("Items", emptyList<Int>() as Collection<Int>).notEmpty()
            field("Flag", none).notNull()
            field("Short", "a").minLength(2)
            field("Long", "abc" as String?).maxLength(2)
            field("Emoji", "\uD83D\uDE00\uD83D\uDE00" as String?).maxCodePoints(1)
            field("Code", "ab ").exactLength(3)
            field("Email", "a@@b").email()
            field("Slug", "a b").matches(Regex("[a-z]+"), "must be letters.")
            field("A", 0).greaterThan(0)
            field("B", 0).atLeast(1)
            field("C", 2).atMost(1)
            field("D", 10).between(1..9)
            field("Price", Money.of("0.00")).price()
            field("Huge", Money.of("10000000000000000")).price()
        }
        assertEquals(
            listOf(
                "Name.NotEmpty", "Id.NotEmpty", "Items.NotEmpty", "Flag.NotEmpty", "Short.MinLength", "Long.MaxLength",
                "Emoji.MaxLength", "Code.Length", "Email.InvalidFormat", "Slug.InvalidFormat", "A.GreaterThan",
                "B.GreaterThanOrEqual", "C.LessThanOrEqual", "D.OutOfRange", "Price.GreaterThan", "Huge.LessThanOrEqual",
            ),
            error?.errors?.map { it.code },
        )
        assertEquals("'Name' must not be empty.", error?.errors?.first()?.description)
    }

    @Test
    fun `valid input has no errors`() = assertNull(
        validate {
            field("Name", "a").notBlank().maxLength(1)
            field("Note", null as String?).maxLength(1).maxCodePoints(1)
            field("Email", " a@b.co ").email()
            field("LocalEmail", "a@b").email()
            field("Code", "abc").exactLength(3)
        },
    )

    private fun value(result: Result<Int>): Any = result.getOrElse { return it.code }

    @Test
    fun `an error is a result, with the problem its kind maps to`() {
        assertEquals(1, value(Ok(1)))
        assertEquals("c", value(DomainError.Problem("c", "d")))
        for ((error, status) in listOf(
            DomainError.Problem("c", "d") to 400, DomainError.NotFound("c", "d") to 404,
            DomainError.Conflict("c", "d") to 409, DomainError.Validation(emptyList()) to 400,
        )) {
            val reply = problem(error)
            assertEquals(status, reply.status.value)
            assertContains(reply.body.orEmpty(), "\"title\":\"${error.code}\"")
        }
        assertEquals("7", HttpProblems.tooManyRequests(7).headers["Retry-After"])
        assertContains(HttpProblems.serviceUnavailable("down").body.orEmpty(), "down")
    }

    @Test
    fun `paging is clamped and tells whether there are more pages`() {
        assertEquals(Paging.of(1, 25), Paging.of(null, null))
        assertEquals(Paging.of(1, 1), Paging.of(-3, 0))
        assertEquals(100, Paging.of(1, 1000).pageSize)
        assertEquals(2_147_483_646L * 100, Paging.of(Int.MAX_VALUE, 100).offset)
        val middle = PagedList(listOf(1), Paging.of(2, 1), 3)
        assertTrue(middle.hasNextPage && middle.hasPreviousPage)
        val last = PagedList(emptyList<Int>(), Paging.of(Int.MAX_VALUE, 100), 3)
        assertFalse(last.hasNextPage)
    }

    @Test
    fun `filters hold only what was set`() {
        val filters = SqlFilters()
        assertEquals("", filters.where)
        filters.add("a = ?", 1)
        filters.add("(b = ? OR c = ?)", 2, 3)
        assertEquals(" WHERE a = ? AND (b = ? OR c = ?)", filters.where)
        assertEquals(listOf<Any>(1, 2, 3), filters.args)
    }

    @Test
    fun `recognises a unique violation of one index`() {
        val violation = RuntimeException(SQLException("duplicate key \"ix_a\"", "23505"))
        assertTrue(violation.violatesUnique("ix_a"))
        assertFalse(violation.violatesUnique("ix_b"))
        assertFalse(SQLException("ix_a", "23503").violatesUnique("ix_a"))
        assertFalse(RuntimeException("ix_a").violatesUnique("ix_a"))
    }

    @Test
    fun `only plain identifiers are put into SQL`() {
        assertEquals("a.b", qualified("a", "b"))
        assertFailsWith<IllegalArgumentException> { qualified("a;", "b") }
        assertFailsWith<IllegalArgumentException> { qualified("a", "B") }
    }

    @Test
    fun `money reads numeric strings from events and writes a JSON number`() {
        val amount = AppJson.decodeFromString<Money>("\"1\"")
        assertEquals(Money.of("1"), amount)
        assertEquals("1.00", AppJson.encodeToString(amount))
        for (json in listOf("\"invalid\"", "[]", "true", "null")) {
            assertFailsWith<SerializationException>(json) { AppJson.decodeFromString<Money>(json) }
        }
    }

    @Test
    fun `ids are time ordered and topics come from event names`() {
        assertTrue(newId().toString() < newId().toString())
        assertEquals("order-placed", topicOf("OrderPlacedIntegrationEvent"))
        assertEquals("shipment-dispatched", topicOf("ShipmentDispatchedIntegrationEvent"))
    }
}
