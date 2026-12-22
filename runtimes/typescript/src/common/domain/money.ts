/**
 * Exact decimal money (conformance spec §5.1): amounts are rounded to 2 places with banker's rounding
 * (half to even) on their decimal digits, and line totals and sums are computed in integer cents.
 * A JavaScript number only carries the value; it is never used for money arithmetic.
 */

const MONEY_TEXT = /^(-?)(\d+)(?:\.(\d+))?(?:e([+-]?\d+))?$/i;

/** Converts an amount to integer cents, rounding its decimal digits half to even. */
export function toCents(amount: number | string): bigint {
  // String(number) yields the shortest text that round-trips, so 12.345 is read as "12.345", not 12.3449999...
  const match = MONEY_TEXT.exec(String(amount).trim());
  if (!match) {
    throw new RangeError(`Not a finite decimal amount: ${String(amount)}`);
  }
  const [, sign = "", whole = "0", fraction = "", exponent = "0"] = match;
  const digits = BigInt(whole + fraction);
  const shift = Number(exponent) - fraction.length + 2;
  let cents: bigint;
  if (shift >= 0) {
    cents = digits * 10n ** BigInt(shift);
  } else {
    const divisor = 10n ** BigInt(-shift);
    const quotient = digits / divisor;
    const twiceRemainder = (digits % divisor) * 2n;
    const roundUp = twiceRemainder > divisor || (twiceRemainder === divisor && quotient % 2n === 1n);
    cents = roundUp ? quotient + 1n : quotient;
  }
  return sign === "-" ? -cents : cents;
}

/** Converts integer cents back to the nearest number, e.g. 804n -> 8.04. */
export function fromCents(cents: bigint): number {
  const negative = cents < 0n;
  const magnitude = negative ? -cents : cents;
  const text = `${negative ? "-" : ""}${magnitude / 100n}.${(magnitude % 100n).toString().padStart(2, "0")}`;
  return Number(text);
}

/** Rounds an amount to 2 places, half to even: 12.345 -> 12.34, 12.355 -> 12.36. */
export function roundMoney(amount: number | string): number {
  return fromCents(toCents(amount));
}

/** unitPrice x quantity, exactly. */
export function multiplyMoney(unitPrice: number, quantity: number): number {
  return fromCents(toCents(unitPrice) * BigInt(quantity));
}

/** The exact sum of amounts. */
export function sumMoney(amounts: readonly number[]): number {
  return fromCents(amounts.reduce((total, amount) => total + toCents(amount), 0n));
}

declare global {
  interface JSON {
    /** Emits `text` verbatim as a JSON number (ES2026, Node 21+). */
    rawJSON(text: string): unknown;
  }
}

/** The largest amount a `numeric(18,2)` money column holds: 9999999999999999.99. */
const MAX_MONEY_CENTS = 999_999_999_999_999_999n;

/**
 * An exact amount in integer cents. It is never carried by a binary double, so 90071992547409.93 keeps its cents;
 * JSON writes it as a plain number with two decimals and PostgreSQL receives its decimal text.
 */
export class Money {
  public static readonly zero = new Money(0n);
  /** The largest amount a money column holds. */
  public static readonly max = new Money(MAX_MONEY_CENTS);

  private constructor(public readonly cents: bigint) {}

  public static fromCents(cents: bigint): Money {
    return new Money(cents);
  }

  /** Rounds an amount (a number, its exact decimal text, or a Money) to 2 places, half to even. */
  public static of(amount: number | string | Money): Money {
    if (amount instanceof Money) {
      return amount;
    }
    const text = String(amount).trim();
    const match = MONEY_TEXT.exec(text);
    // Guard unbounded exponents only. Aggregate totals can exceed a single money column.
    if (match && Math.abs(Number(match[4] ?? "0")) > 40) {
      // Count significant digits before the cents boundary. A long mantissa can offset a large exponent.
      const fraction = match[3] ?? "";
      const digits = ((match[2] ?? "") + fraction).replace(/^0+/, "");
      const centsLength = digits.length + Number(match[4] ?? "0") - fraction.length + 2;
      if (!digits || centsLength < 0) return Money.zero;
      if (centsLength > 18) {
        // One cent over the limit still fails validation without raising ten to an unbounded power.
        return new Money(match[1] === "-" ? -(MAX_MONEY_CENTS + 1n) : MAX_MONEY_CENTS + 1n);
      }
    }
    return new Money(toCents(text));
  }

  public times(quantity: number): Money {
    return new Money(this.cents * BigInt(quantity));
  }

  public plus(other: Money): Money {
    return new Money(this.cents + other.cents);
  }

  public equals(other: Money): boolean {
    return this.cents === other.cents;
  }

  public get isPositive(): boolean {
    return this.cents > 0n;
  }

  /** True when the amount is larger than a money column holds. */
  public get exceedsMoneyColumn(): boolean {
    return this.cents > MAX_MONEY_CENTS;
  }

  /** The exact decimal text with two places, e.g. "12.30". */
  public toString(): string {
    const negative = this.cents < 0n;
    const magnitude = negative ? -this.cents : this.cents;
    return `${negative ? "-" : ""}${magnitude / 100n}.${(magnitude % 100n).toString().padStart(2, "0")}`;
  }

  /** The nearest number, for code that only displays or compares amounts. */
  public toNumber(): number {
    return Number(this.toString());
  }

  /** JSON.stringify writes the exact decimal as a number. */
  public toJSON(): unknown {
    return JSON.rawJSON(this.toString());
  }

  /** node-postgres sends the exact decimal text as the parameter. */
  public toPostgres(): string {
    return this.toString();
  }
}

/** The exact sum of amounts. */
export function sumMoneyExact(amounts: readonly Money[]): Money {
  return amounts.reduce((total, amount) => total.plus(amount), Money.zero);
}
