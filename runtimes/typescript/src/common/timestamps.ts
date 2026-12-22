import pg from "pg";

/**
 * PostgreSQL stores timestamps to the microsecond, but a JavaScript Date holds milliseconds. Timestamps read from
 * the database keep their sub-millisecond digits here, so responses carry the same instant, to the microsecond,
 * as every other runtime.
 */
/** Kept beside the Date, not on it, so a parsed timestamp still compares equal to any other Date of that instant. */
const subMillisecondMicros = new WeakMap<Date, number>();

/** What PostgreSQL sends for a UTC session: "2026-12-13 20:14:32.123456+00", with up to six fractional digits. */
const UTC_TIMESTAMP = /^\d{4}-\d\d-\d\d \d\d:\d\d:\d\d(?:\.\d{1,6})?\+00$/;

/** Date's own ISO parser reads the UTC form much faster than the general parser handles every PostgreSQL format. */
function parseTimestamp(parse: (text: string) => unknown, text: string): unknown {
  return UTC_TIMESTAMP.test(text) ? new Date(`${text.slice(0, 10)}T${text.slice(11, -3)}Z`) : parse(text);
}

const FRACTION = /\.(\d{1,6})/;

function keepMicros(parse: (text: string) => unknown): (text: string) => unknown {
  return (text: string) => {
    const value = parseTimestamp(parse, text);
    if (value instanceof Date) {
      const fraction = FRACTION.exec(text)?.[1];
      if (fraction !== undefined) {
        subMillisecondMicros.set(value, Number(fraction.padEnd(6, "0").slice(3)));
      }
    }
    return value;
  };
}

/** Registers the parsers once per process, for `timestamptz` and `timestamp` columns. */
export function registerTimestampParsers(): void {
  const { builtins } = pg.types;
  for (const oid of [builtins.TIMESTAMPTZ, builtins.TIMESTAMP]) {
    pg.types.setTypeParser(oid, keepMicros(pg.types.getTypeParser(oid)));
  }
}

registerTimestampParsers();

/** RFC 3339 in UTC with six fractional digits ("2026-12-13T20:14:32.123456Z"), as the Rust runtime writes it. */
export function toIsoUtc(value: Date | string): string {
  const date = typeof value === "string" ? new Date(value) : value;
  const micros = subMillisecondMicros.get(date) ?? 0;
  return `${date.toISOString().slice(0, -1)}${micros.toString().padStart(3, "0")}Z`;
}
