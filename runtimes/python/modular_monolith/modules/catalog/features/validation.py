from __future__ import annotations

import re
from decimal import Decimal

from modular_monolith.common.domain import round_money
from modular_monolith.common.kernel import Validator

SLUG_SKU_RE = re.compile(r"^[a-zA-Z0-9-]+$")

MAX_UNIT_PRICE = Decimal("9999999999999999.99")
"""The largest value `catalog.products.unit_price` (numeric(18,2)) holds."""


def check_unit_price(v: Validator, unit_price: Decimal) -> Validator:
    """UnitPrice must be positive once rounded to cents, as it is stored, and fit its column."""
    v.greater_than("UnitPrice", unit_price, Decimal("0"))
    # Rounding a number with a huge exponent fails, so only one that can still round into the column is rounded.
    rounded = round_money(unit_price) if 0 < unit_price < MAX_UNIT_PRICE + 1 else unit_price
    v.less_than_or_equal("UnitPrice", rounded, MAX_UNIT_PRICE)
    if rounded == 0:
        v.add("UnitPrice.GreaterThan", "'UnitPrice' must be at least 0.01 once rounded to cents.")
    return v
