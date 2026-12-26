import pg from "pg";

/**
 * PostgreSQL and events from other runtimes can carry microseconds, but a JavaScript Date holds milliseconds.
 * Keep the extra digits beside the Date so ordinary Date comparisons still work.
 */
const subMillisecondMicros = new WeakMap<Date, number>();

/** What PostgreSQL sends for a UTC session: "2026-12-13 20:14:32.123456+00", with up to six fractional digits. */
const UTC_TIMESTAMP = /^\d{4}-\d\d-\d\d \d\d:\d\d:\d\d(?:\.\d{1,6})?\+00$/;

/** Date's own ISO parser reads the UTC form much faster than the general parser handles every PostgreSQL format. */
function parseTimestamp(parse: (text: string) => unknown, text: string): unknown {
  return UTC_TIMESTAMP.test(text) ? new Date(`${text.slice(0, 10)}T${text.slice(11, -3)}Z`) : parse(text);
}

const FRACTION = /\.(\d{1,6})/;

function rememberMicros(date: Date, text: string): Date {
  const fraction = FRACTION.exec(text)?.[1];
  if (fraction && fraction.length > 3) {
    subMillisecondMicros.set(date, Number(fraction.padEnd(6, "0").slice(3)));
  }
  return date;
}

export function parseEventTimestamp(text: string): Date {
  return rememberMicros(new Date(text), text);
}

function keepMicros(parse: (text: string) => unknown): (text: string) => unknown {
  return (text: string) => {
    const value = parseTimestamp(parse, text);
    return value instanceof Date ? rememberMicros(value, text) : value;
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
  const date = typeof value === "string" ? parseEventTimestamp(value) : value;
  const micros = subMillisecondMicros.get(date) ?? 0;
  return `${date.toISOString().slice(0, -1)}${micros.toString().padStart(3, "0")}Z`;
}
