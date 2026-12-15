pub(crate) fn is_slug_or_sku_chars(raw: &str) -> bool {
    !raw.is_empty() && raw.chars().all(|c| c.is_ascii_alphanumeric() || c == '-')
}

/// UnitPrice is validated as it is stored: rounded to cents, it must be positive and fit
/// `numeric(18,2)`.
pub(crate) fn check_unit_price(
    v: &mut modular_monolith_common::kernel::Validator,
    unit_price: rust_decimal::Decimal,
) {
    let rounded = unit_price.round_dp(2);
    v.check(
        rounded > rust_decimal::Decimal::ZERO,
        "UnitPrice.GreaterThan",
        "'UnitPrice' must be at least 0.01 once rounded to cents.",
    );
    v.check(
        rounded <= crate::catalog::domain::max_unit_price(),
        "UnitPrice.LessThanOrEqual",
        "'UnitPrice' must be at most 9999999999999999.99 once rounded to cents.",
    );
}
