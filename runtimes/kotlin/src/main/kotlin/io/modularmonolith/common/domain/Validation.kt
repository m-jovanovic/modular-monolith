package io.modularmonolith.common.domain

import kotlin.uuid.Uuid

/**
 * Validates every field and returns the failures, or null when the input is valid:
 * ```
 * validate {
 *     field("Name", command.name).notBlank().maxLength(120)
 *     field("Quantity", command.quantity).greaterThan(0)
 * }?.let { return it }
 * ```
 * A field reports only its first failing rule, so chain the rules in the order of the conformance spec (5.1):
 * not empty, length, format, numeric.
 */
inline fun validate(rules: Validator.() -> Unit): DomainError.Validation? = Validator().apply(rules).result()

class Validator {
    private val errors = mutableListOf<FieldError>()

    /** [name] is the request field in PascalCase; an item of a list is indexed (`Items[0].Quantity`). */
    fun <T> field(name: String, value: T): Field<T> = Field(name, value, errors)

    fun result(): DomainError.Validation? = errors.takeIf { it.isNotEmpty() }?.let { DomainError.Validation(it.toList()) }
}

class Field<out T> internal constructor(
    private val name: String,
    private val value: T,
    private val errors: MutableList<FieldError>,
) {
    private var failed = false

    /** Records `<Field>.<rule>` when [isValid] is false and no earlier rule of this field failed. */
    fun rule(rule: String, requirement: String, isValid: (T) -> Boolean): Field<T> {
        if (!failed && !isValid(value)) {
            failed = true
            errors += FieldError("$name.$rule", "'$name' $requirement")
        }
        return this
    }
}

fun Field<String>.notBlank() = rule("NotEmpty", "must not be empty.") { it.isNotBlank() }

@JvmName("uuidNotEmpty")
fun Field<Uuid>.notEmpty() = rule("NotEmpty", "must not be empty.") { it != Uuid.NIL }

@JvmName("listNotEmpty")
fun Field<Collection<*>>.notEmpty() = rule("NotEmpty", "must not be empty.") { it.isNotEmpty() }

fun Field<Any?>.notNull() = rule("NotEmpty", "must not be empty.") { it != null }

private fun String.characters() = codePointCount(0, length)

fun Field<String>.minLength(min: Int) =
    rule("MinLength", "must be at least $min characters.") { it.characters() >= min }

fun <T : String?> Field<T>.maxLength(max: Int) = maxCodePoints(max)

/** Counts characters outside the Basic Multilingual Plane once, as PostgreSQL's `varchar(n)` does. */
fun <T : String?> Field<T>.maxCodePoints(max: Int) =
    rule("MaxLength", "must be $max characters or fewer.") { it == null || it.characters() <= max }

fun Field<String>.exactLength(length: Int) =
    rule("Length", "must be $length characters long.") { it.characters() == length && it == it.trim() }

fun Field<String>.email() = rule("InvalidFormat", "is not a valid email address.") {
    val email = it.trim()
    val at = email.indexOf('@')
    at > 0 && at < email.lastIndex && at == email.lastIndexOf('@')
}

fun Field<String>.matches(pattern: Regex, requirement: String) =
    rule("InvalidFormat", requirement) { pattern.matches(it.trim()) }

fun Field<Int>.greaterThan(min: Int) = rule("GreaterThan", "must be greater than '$min'.") { it > min }

fun Field<Int>.atLeast(min: Int) =
    rule("GreaterThanOrEqual", "must be greater than or equal to '$min'.") { it >= min }

fun Field<Int>.atMost(max: Int) = rule("LessThanOrEqual", "must be less than or equal to '$max'.") { it <= max }

fun Field<Int>.between(range: IntRange) =
    rule("OutOfRange", "must be between ${range.first} and ${range.last}.") { it in range }

/** A price as it is stored: positive once rounded to cents (0.005 is not) and within its column. */
fun Field<Money>.price() = rule("GreaterThan", "must be greater than '0'.") { it.isPositive }
    .rule("LessThanOrEqual", "must be less than or equal to '${Money.MAX}'.") { it.fitsColumn }
