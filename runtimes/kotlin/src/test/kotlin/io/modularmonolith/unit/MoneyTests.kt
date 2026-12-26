package io.modularmonolith.unit

import io.modularmonolith.common.domain.Money
import io.modularmonolith.common.json.AppJson
import kotlinx.serialization.encodeToString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MoneyTests {
    @Test
    fun `rounds half to even`() {
        val expected = mapOf(
            "12.345" to "12.34", "12.355" to "12.36", "12.3450000000000001" to "12.35", "0.005" to "0.00",
            "0.0051" to "0.01", "-0.0000001" to "0.00", "1200" to "1200.00", "1e2" to "100.00",
        )
        for ((amount, rounded) in expected) assertEquals(rounded, Money.of(amount).toString(), amount)
    }

    @Test
    fun `equal amounts are equal whatever their scale`() = assertEquals(Money.of("1.5"), Money.of("1.500"))

    @Test
    fun `computes without a binary double`() {
        assertEquals(Money.of("0.30"), Money.of("0.10") + Money.of("0.20"))
        assertEquals(Money.of("270215977642229.79"), Money.of("90071992547409.93") * 3)
    }

    @Test
    fun `knows what the column holds`() {
        assertTrue(Money.of("9999999999999999.99").fitsColumn)
        assertTrue(Money.of("9999999999999999.994").fitsColumn)
        assertFalse(Money.of("9999999999999999.995").fitsColumn)
        assertFalse(Money.of("1e999999999").fitsColumn)
        assertFalse(Money.of("1e-999999999").isPositive)
    }

    @Test
    fun `is a number in JSON`() {
        assertEquals("90071992547409.93", AppJson.encodeToString(Money.of("90071992547409.93")))
        assertEquals(Money.of("90071992547409.93"), AppJson.decodeFromString<Money>("90071992547409.93"))
    }
}
