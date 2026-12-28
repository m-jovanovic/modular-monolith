import { TrustedProxies } from "./web/trusted-proxies.js";
export interface PgConnectionOptions {
  readonly connectionString?: string;
  readonly host?: string;
  readonly port?: number;
  readonly database?: string;
  readonly user?: string;
  readonly password?: string;
  readonly sslMode?: PgSslMode;
}

/** `require` encrypts without checking the certificate; `verify-ca` checks the chain; `verify-full` also the host name. */
export type PgSslMode = "disable" | "require" | "verify-ca" | "verify-full";

/** Npgsql (`VerifyFull`) and libpq (`verify-full`) spellings, compared without case, dashes or underscores. */
const SSL_MODES: ReadonlyMap<string, PgSslMode> = new Map([
  ["disable", "disable"],
  ["allow", "disable"],
  ["prefer", "disable"],
  ["require", "require"],
  ["verifyca", "verify-ca"],
  ["verifyfull", "verify-full"],
]);

export function parseSslMode(raw: string): PgSslMode {
  const mode = SSL_MODES.get(raw.trim().toLowerCase().replace(/[-_]/g, ""));
  if (!mode) {
    throw new Error(`Unsupported SSL Mode '${raw}' in the database connection string. Use Disable, Require, VerifyCA or VerifyFull.`);
  }
  return mode;
}

export interface OidcConfig {
  readonly authority: string;
  readonly audience: string;
  readonly metadataAddress?: string;
  readonly requireHttpsMetadata: boolean;
  readonly autoProvisionUsers: boolean;
  readonly identityClaimType: string;
  readonly emailClaimType: string;
  readonly firstNameClaimType: string;
  readonly lastNameClaimType: string;
  readonly fullNameClaimType: string;
}

export interface JwtConfig {
  readonly issuer: string;
  readonly audience: string;
  readonly secretKey: string;
  readonly expirationInMinutes: number;
}

import type { EventBusConfig, EventBusTransport } from "./event-bus/create-event-bus.js";

export interface AppConfig {
  readonly port: number;
  /**
   * Server__Workers: Node processes (cluster workers). One process runs on one core; production runs one per core.
   * Each process counts its share of the login limit and keeps its own dead-letter list, so with several of them a
   * dead letter can only be listed and replayed when the request reaches the process that holds it.
   */
  readonly workers: number;
  readonly database: PgConnectionOptions;
  readonly applyMigrationsOnStartup: boolean;
  readonly seedDemoData: boolean;
  /** The first administrator, created or promoted only while no active user has the Admin role. Empty when unset. */
  readonly firstAdmin: {
    readonly email: string;
    readonly password: string;
    readonly oidcSubject: string;
  };
  readonly authMode: "LocalJwt" | "Oidc";
  readonly isOidcMode: boolean;
  readonly oidc: OidcConfig;
  readonly jwt: JwtConfig;
  readonly eventBus: EventBusConfig;
  readonly outbox: {
    readonly maxAttempts: number;
    readonly retryDelaySeconds: number;
    readonly retentionDays: number;
    /** Outbox__Workers: outbox workers per module in one process, before the connection pool guard. */
    readonly workers: number;
  };
  readonly rateLimiting: {
    readonly authPermitLimit: number;
    readonly authWindowSeconds: number;
  };
  /** Gateways whose X-Forwarded-For is believed (ForwardedHeaders__TrustedProxies). */
  readonly trustedProxies: TrustedProxies;
  readonly corsAllowedOrigins: readonly string[];
  readonly otel: {
    readonly serviceName: string;
    readonly otlpEndpoint: string | null;
    /** OTEL_METRIC_EXPORT_INTERVAL in milliseconds (default 60000). */
    readonly metricExportIntervalMs: number;
  };
}

/** The first of the named settings that is not blank, trimmed. Docker Compose passes an unset setting as an empty string. */
function readSetting(env: NodeJS.ProcessEnv, ...names: readonly string[]): { name: string; value: string } | undefined {
  for (const name of names) {
    const value = env[name]?.trim();
    if (value) {
      return { name, value };
    }
  }
  return undefined;
}

function readText(env: NodeJS.ProcessEnv, defaultValue: string, ...names: readonly string[]): string {
  return readSetting(env, ...names)?.value ?? defaultValue;
}

function readBool(env: NodeJS.ProcessEnv, defaultValue: boolean, ...names: readonly string[]): boolean {
  const setting = readSetting(env, ...names);
  if (setting === undefined) {
    return defaultValue;
  }
  const value = setting.value.toLowerCase();
  if (["true", "1", "yes", "on"].includes(value)) {
    return true;
  }
  if (["false", "0", "no", "off"].includes(value)) {
    return false;
  }
  throw new Error(`${setting.name} must be true or false, but is '${setting.value}'.`);
}

function parseInteger(name: string, value: string): number {
  if (!/^[+-]?\d+$/.test(value)) {
    throw new Error(`${name} must be a whole number, but is '${value}'.`);
  }
  return Number(value);
}

function readInt(env: NodeJS.ProcessEnv, defaultValue: number, ...names: readonly string[]): number {
  const setting = readSetting(env, ...names);
  return setting === undefined ? defaultValue : parseInteger(setting.name, setting.value);
}

/** Applies `sslmode` as the key-value form does: node-postgres alone reads `require` as `verify-full`. */
function parseConnectionUrl(url: string): PgConnectionOptions {
  const rawMode = /[?&]sslmode=([^&]*)/i.exec(url)?.[1];
  if (!rawMode) {
    return { connectionString: url };
  }
  const sslMode = parseSslMode(decodeURIComponent(rawMode));
  if (/[?&]ssl(?:rootcert|cert|key)=/i.test(url)) {
    // node-postgres loads the certificate files itself; this makes it read the mode as libpq does.
    return { connectionString: /[?&]uselibpqcompat=/i.test(url) ? url : `${url}&uselibpqcompat=true` };
  }
  return { connectionString: url.replace(/([?&])sslmode=[^&]*(&|$)/i, (_, lead: string, tail: string) => (tail ? lead : "")), sslMode };
}

export function parseDatabaseConnection(rawInput: string): PgConnectionOptions {
  const trimmed = rawInput.trim();
  if (!trimmed) {
    throw new Error("Database connection string is empty.");
  }

  if (trimmed.startsWith("postgres://") || trimmed.startsWith("postgresql://")) {
    return parseConnectionUrl(trimmed);
  }

  const kv = new Map<string, string>();
  // ADO.NET allows semicolons inside quotes and doubles a matching quote to escape it.
  // A sticky match rejects malformed quoting instead of resuming in the middle of a value.
  const setting = /([^;=]*)(?:=\s*(?:"((?:[^"]|"")*)"|'((?:[^']|'')*)'|((?![\s"'])[^;]*))\s*)?(?:;|$)/y;
  while (setting.lastIndex < trimmed.length) {
    const match = setting.exec(trimmed);
    if (!match) {
      throw new Error("Malformed quoted database setting.");
    }
    const [, key, double, single, plain] = match;
    const value = double?.replaceAll('""', '"') ?? single?.replaceAll("''", "'") ?? plain?.trimEnd();
    if (value !== undefined) kv.set(key!.trim().toLowerCase(), value);
  }

  const host = kv.get("host") ?? kv.get("server") ?? "localhost";
  const port = parseInteger("Port in the database connection string", kv.get("port") || "5432");
  const database = kv.get("database") ?? kv.get("initial catalog") ?? "modular_monolith";
  const user = kv.get("username") ?? kv.get("user id") ?? kv.get("uid") ?? kv.get("user") ?? "modular_monolith";
  const password = kv.get("password") ?? kv.get("pwd") ?? "";
  const sslMode = parseSslMode(kv.get("ssl mode") ?? kv.get("sslmode") ?? "disable");

  return {
    host,
    port,
    database,
    user,
    password,
    sslMode,
  };
}

export function isKnownInsecureJwtSecret(secret: string): boolean {
  const normalized = secret.trim().toLowerCase();
  return (
    normalized.length === 0 ||
    normalized.startsWith("modular-monolith-local-development-jwt-signing-key") ||
    normalized.startsWith("replace-with-") ||
    normalized.includes("change-in-production")
  );
}

function parseTransport(raw: string): EventBusTransport {
  const value = raw.toLowerCase();
  if (value === "inmemory") return "InMemory";
  if (value === "rabbitmq") return "RabbitMq";
  throw new Error("EventBus__Transport must be InMemory or RabbitMq.");
}

export function loadAppConfig(env: NodeJS.ProcessEnv = process.env): AppConfig {
  // ASPNETCORE_HTTP_PORTS can list several ports; the first one is used.
  const port = parseInteger("PORT", readText(env, "8080", "PORT", "ASPNETCORE_HTTP_PORTS").split(";")[0]!.trim());

  const database = parseDatabaseConnection(
    readText(
      env,
      "Host=localhost;Port=5432;Database=modular_monolith;Username=modular_monolith;Password=modular_monolith_dev_password",
      "DATABASE_URL",
      "ConnectionStrings__Database",
    ),
  );

  const applyMigrationsOnStartup = readBool(env, true, "Database__ApplyMigrationsOnStartup", "DATABASE_APPLY_MIGRATIONS");

  const rawAuthMode = readText(env, "LocalJwt", "Authentication__Mode", "AUTH_MODE");
  const isOidcMode = rawAuthMode.toLowerCase() === "oidc";
  const authMode: "LocalJwt" | "Oidc" = isOidcMode ? "Oidc" : "LocalJwt";

  const isDevelopment = readText(env, "", "ASPNETCORE_ENVIRONMENT", "APP_ENV", "NODE_ENV").toLowerCase() === "development";

  const seedDemoData =
    readBool(env, true, "Database__SeedDemoData", "DATABASE_SEED_DEMO_DATA") && isDevelopment && !isOidcMode;
  if (!["localjwt", "oidc"].includes(rawAuthMode.toLowerCase())) {
    throw new Error("Authentication:Mode must be LocalJwt or Oidc.");
  }
  const oidc: OidcConfig = {
    authority: readText(env, "", "Authentication__Oidc__Authority", "AUTH_OIDC_AUTHORITY"),
    audience: readText(env, "", "Authentication__Oidc__Audience", "AUTH_OIDC_AUDIENCE"),
    metadataAddress: readText(env, "", "Authentication__Oidc__MetadataAddress", "AUTH_OIDC_METADATA_ADDRESS"),
    requireHttpsMetadata: readBool(env, true, "Authentication__Oidc__RequireHttpsMetadata", "AUTH_OIDC_REQUIRE_HTTPS"),
    autoProvisionUsers: readBool(env, true, "Authentication__Oidc__AutoProvisionUsers", "AUTH_OIDC_AUTO_PROVISION_USERS"),
    identityClaimType: readText(env, "sub", "Authentication__Oidc__IdentityClaimType"),
    emailClaimType: readText(env, "email", "Authentication__Oidc__EmailClaimType"),
    firstNameClaimType: readText(env, "given_name", "Authentication__Oidc__FirstNameClaimType"),
    lastNameClaimType: readText(env, "family_name", "Authentication__Oidc__LastNameClaimType"),
    fullNameClaimType: readText(env, "name", "Authentication__Oidc__FullNameClaimType"),
  };

  if (isOidcMode && !oidc.audience && oidc.authority) {
    throw new Error("Authentication:Oidc:Audience is required in Oidc mode.");
  }
  const configuredSecret = readText(env, "", "Jwt__SecretKey", "JWT_SECRET_KEY");
  const resolvedSecret =
    configuredSecret.length > 0
      ? configuredSecret
      : isDevelopment
        ? "modular-monolith-local-development-jwt-signing-key-do-not-use-in-production-64b!"
        : "";

  const jwt: JwtConfig = {
    issuer: readText(env, "modular-monolith-api", "Jwt__Issuer", "JWT_ISSUER"),
    audience: readText(env, "modular-monolith-web", "Jwt__Audience", "JWT_AUDIENCE"),
    secretKey: resolvedSecret,
    expirationInMinutes: readInt(env, 60, "Jwt__ExpirationInMinutes", "JWT_EXPIRATION_MINUTES"),
  };

  if (!isOidcMode) {
    if (Buffer.byteLength(jwt.secretKey, "utf8") < 64) {
      throw new Error(
        "Jwt:SecretKey must be configured and at least 64 bytes long for HS512 when Authentication:Mode is 'LocalJwt'.",
      );
    }
    if (!isDevelopment && isKnownInsecureJwtSecret(jwt.secretKey)) {
      throw new Error(
        "Jwt:SecretKey cannot use a development or placeholder secret outside the Development environment.",
      );
    }
  } else if (!oidc.authority) {
    throw new Error(
      "Authentication:Oidc:Authority must be configured when Authentication:Mode is 'Oidc'.",
    );
  }

  const firstAdmin = {
    email: readText(env, "", "FirstAdmin__Email", "FIRST_ADMIN_EMAIL"),
    password: env["FirstAdmin__Password"] || env["FIRST_ADMIN_PASSWORD"] || "", // not trimmed: login compares it as typed
    oidcSubject: readText(env, "", "FirstAdmin__OidcSubject", "FIRST_ADMIN_OIDC_SUBJECT"),
  };
  if (!isOidcMode && (firstAdmin.email === "") !== (firstAdmin.password === "")) {
    throw new Error("FirstAdmin:Email and FirstAdmin:Password must be configured together.");
  }

  const indexedCors: string[] = [];
  for (let i = 0; i < 10; i += 1) {
    const val = env[`Cors__AllowedOrigins__${i}`];
    if (val && val.trim().length > 0) {
      indexedCors.push(val.trim());
    }
  }
  if (indexedCors.length === 0 && env["CORS_ALLOWED_ORIGINS"]) {
    for (const part of env["CORS_ALLOWED_ORIGINS"].split(",")) {
      if (part.trim()) {
        indexedCors.push(part.trim());
      }
    }
  }
  const corsAllowedOrigins =
    indexedCors.length > 0
      ? indexedCors
      : [
          "http://localhost:3000",
          "http://127.0.0.1:3000",
          "http://localhost:5173",
          "http://127.0.0.1:5173",
        ];

  return {
    port,
    workers: Math.max(1, readInt(env, 1, "Server__Workers")),
    database,
    applyMigrationsOnStartup,
    seedDemoData,
    firstAdmin,
    authMode,
    isOidcMode,
    oidc,
    jwt,
    eventBus: {
      channelCapacity: Math.max(16, readInt(env, 1024, "EventBus__ChannelCapacity")),
      maxDeliveryAttempts: Math.max(1, readInt(env, 3, "EventBus__MaxDeliveryAttempts")),
      initialRetryDelayMs: Math.max(0, readInt(env, 75, "EventBus__InitialRetryDelayMs")),
      consumerConcurrency: Math.max(1, readInt(env, 4, "EventBus__ConsumerConcurrency")),
      transport: parseTransport(readText(env, "InMemory", "EventBus__Transport")),
      rabbitMq: {
        connectionString: readText(env, "amqp://guest:guest@localhost:5672/", "EventBus__RabbitMq__ConnectionString"),
        exchange: readText(env, "integration-events", "EventBus__RabbitMq__Exchange"),
      },
    },
    outbox: {
      maxAttempts: Math.max(1, readInt(env, 10, "Outbox__MaxAttempts")),
      retryDelaySeconds: Math.max(0, readInt(env, 30, "Outbox__RetryDelaySeconds")),
      retentionDays: readInt(env, 7, "Outbox__RetentionDays"),
      workers: Math.max(1, readInt(env, 4, "Outbox__Workers")),
    },
    rateLimiting: {
      authPermitLimit: Math.max(1, readInt(env, 20, "RateLimiting__AuthPermitLimit")),
      authWindowSeconds: Math.max(1, readInt(env, 60, "RateLimiting__AuthWindowSeconds")),
    },
    trustedProxies: TrustedProxies.parse(env["ForwardedHeaders__TrustedProxies"]),
    corsAllowedOrigins,
    otel: {
      serviceName: readText(env, "ModularMonolith.Api", "OTEL_SERVICE_NAME"),
      otlpEndpoint: readSetting(env, "OTEL_EXPORTER_OTLP_HTTP_ENDPOINT")?.value ??
        (env["OTEL_EXPORTER_OTLP_PROTOCOL"]?.trim().toLowerCase() === "grpc"
          ? null
          : readSetting(env, "OTEL_EXPORTER_OTLP_ENDPOINT")?.value ?? null),
      metricExportIntervalMs: Math.max(100, readInt(env, 60_000, "OTEL_METRIC_EXPORT_INTERVAL")),
    },
  };
}
