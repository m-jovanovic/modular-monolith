package io.modularmonolith.modules.orders.database;

import java.math.BigDecimal;

/** An amount in one currency. */
public record CurrencyAmountRow(String currency, BigDecimal amount) {
}
