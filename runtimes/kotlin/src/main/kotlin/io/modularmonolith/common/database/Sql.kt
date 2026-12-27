package io.modularmonolith.common.database

import io.modularmonolith.common.domain.Money
import java.math.BigDecimal
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlin.time.Instant
import kotlin.time.toJavaInstant
import kotlin.time.toKotlinInstant
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/** The current row of a query result, read by column name in the types the domain uses. */
class Row(private val result: ResultSet) {
    fun uuid(column: String): Uuid = required(column, uuidOrNull(column))

    fun uuidOrNull(column: String): Uuid? = result.getObject(column, UUID::class.java)?.toKotlinUuid()

    fun string(column: String): String = required(column, stringOrNull(column))

    fun stringOrNull(column: String): String? = result.getString(column)

    fun strings(column: String): List<String> {
        val values = required(column, result.getArray(column))
        try {
            return (values.array as Array<*>).map { it as String }
        } finally {
            values.free()
        }
    }

    fun int(column: String): Int = required(column, result.getInt(column).takeUnless { result.wasNull() })

    fun long(column: String): Long = required(column, longOrNull(column))

    fun longOrNull(column: String): Long? = result.getLong(column).takeUnless { result.wasNull() }

    fun boolean(column: String): Boolean = required(column, result.getBoolean(column).takeUnless { result.wasNull() })

    fun money(column: String): Money = Money.of(required<BigDecimal>(column, result.getBigDecimal(column)))

    fun instant(column: String): Instant = required(column, instantOrNull(column))

    fun instantOrNull(column: String): Instant? =
        result.getObject(column, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant()

    private fun <T : Any> required(column: String, value: T?): T = checkNotNull(value) { "Column '$column' is NULL." }
}

/** A PostgreSQL array parameter, for `= ANY(?)` and `unnest(?)`. */
class SqlArray internal constructor(internal val elementType: String, internal val elements: Array<Any>)

fun uuidArray(ids: Collection<Uuid>) = SqlArray("uuid", ids.map { it.toJavaUuid() }.toTypedArray())

fun textArray(values: Collection<String>) = SqlArray("text", values.toTypedArray())

/** Binds the parameters in the types the domain uses; an enum is stored as its name. */
internal fun PreparedStatement.bind(args: List<Any?>) = args.forEachIndexed { index, value ->
    val position = index + 1
    when (value) {
        is Uuid -> setObject(position, value.toJavaUuid())
        is Instant -> setObject(position, OffsetDateTime.ofInstant(value.toJavaInstant(), ZoneOffset.UTC))
        is Money -> setBigDecimal(position, value.amount)
        is Enum<*> -> setString(position, value.name)
        is SqlArray -> setArray(position, connection.createArrayOf(value.elementType, value.elements))
        else -> setObject(position, value)
    }
}

/**
 * The filters a query applies and the values their `?` placeholders bind, in the same order.
 *
 * A filter the caller did not set stays out of the statement. Written as `? IS NULL OR column = ?` it would need a
 * plan made for each call's values to use an index; a statement that holds only its real filters gets a plan
 * PostgreSQL can cache.
 */
class SqlFilters {
    private val conditions = mutableListOf<String>()
    private val values = mutableListOf<Any>()

    /** The bound values, in placeholder order. */
    val args: List<Any> get() = values

    /** ` WHERE a AND b` for the filters added, or nothing when there are none. */
    val where: String get() = if (conditions.isEmpty()) "" else conditions.joinToString(" AND ", prefix = " WHERE ")

    /** Adds a filter with one value for each of its placeholders. */
    fun add(condition: String, vararg args: Any) {
        conditions += condition
        values.addAll(args)
    }
}

/**
 * Runs [block] and answers with [onViolation] when it breaks the unique index [index]: a concurrent request inserted
 * the same key between this one's check and its insert. Wrap the whole transaction, because PostgreSQL refuses further
 * statements in one that failed.
 */
inline fun <T> recoverUniqueViolation(index: String, onViolation: () -> T, block: () -> T): T = try {
    block()
} catch (failure: Exception) {
    if (!failure.violatesUnique(index)) throw failure
    onViolation()
}

/** True when this is, or was caused by, PostgreSQL's unique violation (23505) of the index [index]. */
fun Throwable.violatesUnique(index: String): Boolean = generateSequence(this) { it.cause }
    .any { it is SQLException && it.sqlState == "23505" && index in it.message.orEmpty() }

private val IDENTIFIER = Regex("[a-z_][a-z0-9_]*")

/** `schema.table` for the shared outbox and inbox SQL, which cannot name its schema in the text. */
internal fun qualified(schema: String, table: String): String {
    require(IDENTIFIER.matches(schema) && IDENTIFIER.matches(table)) { "Invalid SQL identifier: $schema.$table" }
    return "$schema.$table"
}
