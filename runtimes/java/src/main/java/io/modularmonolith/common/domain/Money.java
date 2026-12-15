package io.modularmonolith.common.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Money rules shared by every module: two decimals, rounded half to even, and a {@code numeric(18,2)} column. */
public final class Money {
    /** The largest amount a {@code numeric(18,2)} money column holds. */
    public static final BigDecimal MAX = new BigDecimal("9999999999999999.99");

    private static final BigDecimal BELOW_HALF_CENT = new BigDecimal("0.001");
    private static final BigDecimal FAR_BEYOND_MAX = new BigDecimal("1e20");

    private Money() {
    }

    /**
     * Rounds to cents, half to even. An amount far smaller than a cent is zero and one far beyond {@link #MAX} is
     * returned as it is, so an exponent such as 1e999999999 never builds a huge number.
     */
    public static BigDecimal round(BigDecimal amount) {
        BigDecimal magnitude = amount.abs();
        if (magnitude.compareTo(BELOW_HALF_CENT) < 0) {
            return BigDecimal.ZERO.setScale(2);
        }
        if (magnitude.compareTo(FAR_BEYOND_MAX) > 0) {
            return amount;
        }
        return amount.setScale(2, RoundingMode.HALF_EVEN);
    }

    /** True when the (rounded) amount fits a money column. */
    public static boolean fitsColumn(BigDecimal amount) {
        return amount.compareTo(MAX) <= 0;
    }
}
