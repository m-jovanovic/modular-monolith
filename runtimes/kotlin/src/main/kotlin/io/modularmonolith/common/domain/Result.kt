package io.modularmonolith.common.domain

/**
 * The outcome of an operation that can fail for an expected reason. A [DomainError] is itself a `Result`, so a use
 * case returns one directly: `return ProductErrors.notFound(id)`. Exceptions are for infrastructure faults.
 */
sealed interface Result<out T>

data class Ok<out T>(val value: T) : Result<T>

/** Success of an operation that has nothing to return. */
val Done: Ok<Unit> = Ok(Unit)

sealed class DomainError : Result<Nothing> {
    abstract val code: String
    abstract val description: String

    /** A business rule refuses the request (400). */
    data class Problem(override val code: String, override val description: String) : DomainError()

    data class NotFound(override val code: String, override val description: String) : DomainError()

    data class Conflict(override val code: String, override val description: String) : DomainError()

    /** Invalid input (400): every field that failed, each with its first failing rule. */
    data class Validation(val errors: List<FieldError>) : DomainError() {
        override val code = "General.Validation"
        override val description = "One or more validation errors occurred."
    }
}

/** [code] is `<Field>.<Rule>`, for example `Email.NotEmpty`. */
data class FieldError(val code: String, val description: String)

/** The value, or whatever [onError] does with the error; it must leave the enclosing function. */
inline fun <T> Result<T>.getOrElse(onError: (DomainError) -> Nothing): T = when (this) {
    is Ok -> value
    is DomainError -> onError(this)
}
