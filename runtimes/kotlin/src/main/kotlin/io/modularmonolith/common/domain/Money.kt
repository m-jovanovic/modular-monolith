package io.modularmonolith.common.domain

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * An amount in cents precision: always two decimals, rounded half to even. JSON carries it as a number, read from its
 * text and never through a binary double.
 */
@JvmInline
@Serializable(with = MoneySerializer::class)
value class Money private constructor(val amount: BigDecimal) : Comparable<Money> {
    val isPositive: Boolean get() = amount.signum() > 0

    /** False when the amount is larger than the `numeric(18,2)` columns that hold money. */
    val fitsColumn: Boolean get() = this <= MAX

    operator fun plus(other: Money): Money = of(amount + other.amount)

    operator fun times(quantity: Int): Money = of(amount * quantity.toBigDecimal())

    override fun compareTo(other: Money): Int = amount.compareTo(other.amount)

    override fun toString(): String = amount.toPlainString()

    companion object {
        private val BELOW_HALF_CENT = BigDecimal("0.001")
        private val FAR_BEYOND_MAX = BigDecimal("1e20")

        val ZERO = Money(BigDecimal("0.00"))
        val MAX = Money(BigDecimal("9999999999999999.99"))

        /**
         * Rounds to cents. An amount far below a cent is zero and one far beyond [MAX] stays as it is, so an exponent
         * such as `1e999999999` never builds a huge number.
         */
        fun of(amount: BigDecimal): Money {
            val magnitude = amount.abs()
            return when {
                magnitude < BELOW_HALF_CENT -> ZERO
                magnitude > FAR_BEYOND_MAX -> Money(amount)
                else -> Money(amount.setScale(2, RoundingMode.HALF_EVEN))
            }
        }

        fun of(amount: String): Money = of(BigDecimal(amount))
    }
}

object MoneySerializer : KSerializer<Money> {
    override val descriptor = PrimitiveSerialDescriptor("io.modularmonolith.Money", PrimitiveKind.DOUBLE)

    override fun serialize(encoder: Encoder, value: Money) {
        check(encoder is JsonEncoder) { "Money is only written as JSON." }
        encoder.encodeJsonElement(JsonUnquotedLiteral(value.toString()))
    }

    override fun deserialize(decoder: Decoder): Money {
        check(decoder is JsonDecoder) { "Money is only read from JSON." }
        val number = decoder.decodeJsonElement() as? JsonPrimitive
        // Other runtimes may send decimal strings in events. RequestJson still requires numbers over HTTP.
        val amount = number?.content?.toBigDecimalOrNull()
            ?: throw SerializationException("An amount of money must be numeric.")
        return Money.of(amount)
    }
}
