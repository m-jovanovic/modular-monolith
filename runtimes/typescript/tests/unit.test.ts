import assert from "node:assert/strict";
import http from "node:http";
import { EventEmitter } from "node:events";
import { fixedWindowRateLimit } from "../src/common/web/rate-limit.js";
import { createHash, createSign, generateKeyPairSync } from "node:crypto";
import type { AddressInfo } from "node:net";
import { describe, it, mock } from "node:test";
import { setTimeout as delay } from "node:timers/promises";
import { Hono } from "hono";
import pg from "pg";
import { pooledRandomBytes } from "../src/common/random.js";
import { toIsoUtc } from "../src/common/timestamps.js";
import { createChildTraceContext, createTraceContext, getCurrentTraceContext, getCurrentTraceParent, getSpanExporter, parseTraceParent, type RecordedSpan, runWithSpan, setSpanExporter, type SpanExporter } from "../src/common/telemetry.js";
import { createPagedList, INT32_MAX, INT32_MIN, isValidEmail, isValidUuid, AppError, normalizePaging, pagingFromQuery } from "../src/common/kernel.js";
import { TrustedProxies } from "../src/common/web/trusted-proxies.js";
import { DemoOpeningStock } from "../src/modules/inventory/features/demo-opening-stock.js";
import { buildTopicName, type IEventBus, type IIntegrationEvent } from "../src/common/event-bus/events.js";
import { compactUuidSuffixUpper, Errors, ErrorType, formatDateStampUtc, fromCents, isValidationError, Money, multiplyMoney, newUuid, Result, roundMoney, sumMoney, toCents } from "../src/common/domain/index.js";
import { BoundedAsyncChannel } from "../src/common/event-bus/bounded-channel.js";
import { createEventBus } from "../src/common/event-bus/create-event-bus.js";
import { SubscriptionDispatcher } from "../src/common/event-bus/dispatcher.js";
import { InMemoryEventBus } from "../src/common/event-bus/in-memory-event-bus.js";
import { EventBusSubscriptions } from "../src/common/event-bus/subscriptions.js";
import { createSystemRouter } from "../src/api/system.js";
import { closeServer } from "../src/api/shutdown.js";
import { ModuleSchemaRegistry } from "../src/common/migration.js";
import { Argon2idPasswordHasher } from "../src/common/auth/crypto.js";
import { createIdempotentIntegrationEventHandler } from "../src/common/inbox/inbox.js";
import { extractExternalIdentity, HmacJwtProvider, OidcJwtVerifier, readClaimString } from "../src/common/auth/jwt.js";
import { InMemoryCacheService } from "../src/common/auth/cache.js";
import { systemClock } from "../src/common/kernel.js";
import { effectiveOutboxWorkers, insertOutboxMessages, ModuleOutboxProcessor, nextOutboxAttempt, outboxWireName, OutboxActivityTracker, OutboxSerializerRegistry, OutboxWakeupSignal } from "../src/common/outbox/outbox.js";
import { isKnownInsecureJwtSecret, loadAppConfig, parseDatabaseConnection, parseSslMode } from "../src/common/config.js";
import { OtlpHttpExporter } from "../src/common/otel.js";
import { HTTP_DURATION_BOUNDS, MetricNames, Metrics } from "../src/common/metrics.js";
import { logger } from "../src/common/logger.js";
import { type AppHttpEnv, MAX_REQUEST_BODY_BYTES, parseJsonBody, problemResponse, requestBodyLimit, requirePermission, resultProblemResponse, toProblemDetails } from "../src/common/web/api-results.js";
import { createPgPool, DATABASE_CONNECTION_TIMEOUT_MS, isUniqueViolation, pgSslOptions, requireConnectionsPerModule, waitForDatabase } from "../src/common/database.js";
import { validateLoginUser } from "../src/modules/users/features/login-user.js";
import { validateRegisterUser } from "../src/modules/users/features/register-user.js";
import { validateCreateProduct } from "../src/modules/catalog/features/create-product.js";
import { validateDispatchShipment } from "../src/modules/shipments/features/dispatch-shipment.js";
import { isEmailConflict } from "../src/modules/users/database/users-db.js";
import { isCategorySlugConflict, isSkuConflict } from "../src/modules/catalog/database/catalog-db.js";
import { describeShortages, MAX_REJECTION_REASON_LENGTH } from "../src/modules/inventory/features/reserve-order-stock.js";
import { MAX_ORDER_LINES, validatePlaceOrder } from "../src/modules/orders/features/place-order.js";
import { CatalogErrors, Category, Product } from "../src/modules/catalog/domain/index.js";
import { InventoryErrors, StockItem, StockReservation } from "../src/modules/inventory/domain/index.js";
import { Customer, Order, OrderErrors, type OrderPlacedDomainEvent } from "../src/modules/orders/domain/index.js";
import { OrderCancellation, Shipment, ShipmentErrors } from "../src/modules/shipments/domain/index.js";
import { Role, User, UserErrors, type UserProfileUpdatedDomainEvent } from "../src/modules/users/domain/index.js";
import { createUsersOutboxSerializer } from "../src/modules/users/index.js";
import { createCatalogOutboxSerializer } from "../src/modules/catalog/index.js";
import { createUserProfileUpdatedDomainEventHandler } from "../src/modules/users/features/update-user-profile.js";
const FIXED_NOW = new Date("2026-12-03T12:00:00.000Z");

describe("Cryptography, JWT, OIDC, and Configuration", () => {
  it("limits login/register attempts per client in a fixed window with a 429 ProblemDetails", async () => {
    const app = new Hono<AppHttpEnv>();
    app.use("*", fixedWindowRateLimit({ permitLimit: 2, windowSeconds: 60, clientKey: (c) => c.req.header("x-test-client") ?? "a" }));
    app.post("/", (c) => c.body(null, 204));
    const post = (client: string) => app.request("/", { method: "POST", headers: { "x-test-client": client } });
    assert.equal((await post("a")).status, 204);
    assert.equal((await post("a")).status, 204);
    const limited = await post("a");
    assert.equal(limited.status, 429);
    assert.ok(Number(limited.headers.get("Retry-After")) > 0);
    assert.equal(limited.headers.get("Content-Type"), "application/problem+json; charset=utf-8");
    assert.equal(((await limited.json()) as { status: number }).status, 429);
    assert.equal((await post("b")).status, 204);
  });
  it("Argon2id PHC hashes, matches canonical vector, rejects non-Argon2id hashes, and rejects invalid inputs", async () => {
    const hasher = new Argon2idPasswordHasher();
    const salt = Buffer.from("000102030405060708090A0B0C0D0E0F", "hex");
    const expectedArgon2 =
      "$argon2id$v=19$m=19456,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$hFDIdEJ2XZhoZoy4PXLzYUEuMaEMBvk96XyNVwczjpY";
    const legacyPbkdf2 =
      "052FA53CFC3153F254681FEAA8AD99823A64DF0C897AA211AC06E8236D1A56BF-000102030405060708090A0B0C0D0E0F";

    const actual = await hasher.hashWithSalt("Demo!Admin123", salt);
    assert.equal(actual, expectedArgon2);
    assert.equal(await hasher.verify("Demo!Admin123", expectedArgon2), true);
    assert.equal(await hasher.verify("WrongPassword123", expectedArgon2), false);
    assert.equal(await hasher.verify("Demo!Admin123", legacyPbkdf2), false);
    assert.equal(await hasher.verify("Demo!Admin123", "malformed-hash"), false);
    assert.equal(await hasher.verify("Demo!Admin123", "a-b-c"), false);
    assert.equal(await hasher.verify("Demo!Admin123", "ABCD-00010203"), false);
    assert.equal(await hasher.verify("Demo!Admin123", ""), false);
    assert.equal(await hasher.verify("Demo!Admin123", "$argon2id$v=18$m=19456,t=2,p=1$AAEC$AAAA"), false);
    assert.equal(await hasher.verify("Demo!Admin123", "$argon2id$v=19$x=1$AAECAwQFBgcICQoLDA0ODw$hFDIdEJ2XZhoZoy4PXLzYUEuMaEMBvk96XyNVwczjpY"), false);
    assert.equal(await hasher.verify("Demo!Admin123", "$argon2id$v=19$m=4,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$hFDIdEJ2XZhoZoy4PXLzYUEuMaEMBvk96XyNVwczjpY"), false);
    assert.equal(await hasher.verify("Demo!Admin123", "$argon2id$v=19$m=19456,t=2,p=1$***$***"), false);

    const randomHashed = await hasher.hash("SuperSecret#99");
    assert.ok(randomHashed.startsWith("$argon2id$v=19$m=19456,t=2,p=1$"));
    assert.equal(await hasher.verify("SuperSecret#99", randomHashed), true);
    assert.equal(await hasher.verify("OtherPassword", randomHashed), false);
  });

  it("a burst of password hashes does not hold up JWT verification and finishes in order", async () => {
    const hasher = new Argon2idPasswordHasher();
    const jwt = new HmacJwtProvider({
      issuer: "test-issuer",
      audience: "test-audience",
      secretKey: "test-only-signing-key-0123456789abcdef0123456789abcdef0123456789",
      expirationInMinutes: 5,
    });
    const token = await jwt.createToken("user", "identity", "user@example.com", ["Customer"]);

    const finished: number[] = [];
    const hashes = Array.from({ length: 16 }, async (_, i) => {
      await hasher.hash("SuperSecret#99");
      finished.push(i);
    });
    assert.ok(await jwt.verifyToken(token));
    // Behind the hashes in libuv's queue, the token would wait for most of the sixteen.
    assert.ok(finished.length <= 4, `${finished.length} hashes finished before the token was verified`);

    await Promise.all(hashes);
    assert.equal(finished.length, 16);
    assert.ok(finished.indexOf(15) >= 12, "the last hash to arrive does not overtake the ones that wait");
  });

  it("skips a waiting password hash whose client went away and still serves the ones behind it", async () => {
    const hasher = new Argon2idPasswordHasher();
    const client = new AbortController();
    const running = Array.from({ length: 4 }, () => hasher.hash("SuperSecret#99"));
    const abandoned = Array.from({ length: 4 }, () => hasher.hash("SuperSecret#99", client.signal));
    const behind = hasher.hash("SuperSecret#99");
    client.abort();

    for (const result of await Promise.allSettled(abandoned)) {
      assert.equal(result.status, "rejected");
    }
    assert.equal((await Promise.all(running)).length, 4);
    assert.ok(await hasher.verify("SuperSecret#99", await behind));
  });

  it("a password hash that fails gives its slot back", async () => {
    const hasher = new Argon2idPasswordHasher();
    // Sixteen lanes need at least 128 KiB, so OpenSSL refuses this one.
    const refused = `$argon2id$v=19$m=8,t=1,p=16$${"A".repeat(22)}$${"A".repeat(43)}`;
    for (const result of await Promise.allSettled(Array.from({ length: 8 }, () => hasher.verify("SuperSecret#99", refused)))) {
      assert.equal(result.status, "rejected");
    }
    assert.ok(await hasher.verify("SuperSecret#99", await hasher.hash("SuperSecret#99")));
  });

  it("HS512 JWT signs and validates claims, roles, audience, issuer, nbf, and mandatory exp via jose", async () => {
    const testSecret = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef-unit";
    const jwt = new HmacJwtProvider({
      issuer: "modular-monolith-api",
      audience: "modular-monolith-web",
      secretKey: testSecret,
      expirationInMinutes: 60,
    });

    const userId = newUuid();
    const singleRoleToken = await jwt.createToken(userId, userId, "admin@example.com", ["Admin"]);
    const claims = await jwt.verifyToken(singleRoleToken);
    assert.ok(claims);
    assert.equal(claims.sub, userId);
    assert.equal(claims.email, "admin@example.com");
    assert.equal(claims.iss, "modular-monolith-api");
    assert.equal(claims.aud, "modular-monolith-web");
    assert.equal(claims["role"], "Admin");

    const multiRoleToken = await jwt.createToken(userId, userId, "ops@example.com", [
      "Admin",
      "WarehouseOperator",
    ]);
    const multiClaims = await jwt.verifyToken(multiRoleToken);
    assert.deepEqual(multiClaims?.["role"], ["Admin", "WarehouseOperator"]);

    assert.equal(await jwt.verifyToken(`${singleRoleToken}tampered`), null);
    assert.equal(await jwt.verifyToken("not-a-jwt"), null);
    assert.equal(await jwt.verifyToken("a..c"), null);
    assert.equal(await jwt.verifyToken("!!!.!!!.!!!"), null);

    // Wrong alg
    const wrongAlgHeader = Buffer.from(JSON.stringify({ alg: "HS256", typ: "JWT" })).toString(
      "base64url",
    );
    const parts = singleRoleToken.split(".");
    assert.equal(await jwt.verifyToken(`${wrongAlgHeader}.${parts[1]}.${parts[2]}`), null);

    // Expired token
    const expiredJwt = new HmacJwtProvider({
      issuer: "modular-monolith-api",
      audience: "modular-monolith-web",
      secretKey: testSecret,
      expirationInMinutes: -5,
    });
    const expiredToken = await expiredJwt.createToken(userId, userId, "a@b.io", ["Customer"]);
    assert.equal(await jwt.verifyToken(expiredToken), null);

    // Wrong issuer
    const wrongIssuerJwt = new HmacJwtProvider({
      issuer: "other-issuer",
      audience: "modular-monolith-web",
      secretKey: testSecret,
      expirationInMinutes: 60,
    });
    assert.equal(
      await jwt.verifyToken(await wrongIssuerJwt.createToken(userId, userId, "a@b.io", ["Customer"])),
      null,
    );

    // Wrong audience
    const wrongAudJwt = new HmacJwtProvider({
      issuer: "modular-monolith-api",
      audience: "other-aud",
      secretKey: testSecret,
      expirationInMinutes: 60,
    });
    assert.equal(
      await jwt.verifyToken(await wrongAudJwt.createToken(userId, userId, "a@b.io", ["Customer"])),
      null,
    );
  });

  it("OidcJwtVerifier verifies RS256 and ES256 tokens against mock JWKS and caches keys", async () => {
    const rsaPair = generateKeyPairSync("rsa", { modulusLength: 2048 });
    const ecPair = generateKeyPairSync("ec", { namedCurve: "prime256v1" });
    const rsaJwk = { ...rsaPair.publicKey.export({ format: "jwk" }), kid: "rsa-key-1" };
    const ecJwk = { ...ecPair.publicKey.export({ format: "jwk" }), kid: "ec-key-1" };

    let jwksHits = 0;
    let mode: "ok" | "bad-discovery" | "missing-jwks-uri" | "bad-jwks" = "ok";

    const server = http.createServer((req, res) => {
      const addr = server.address() as AddressInfo;
      const baseUrl = `http://127.0.0.1:${addr.port}`;
      if (req.url === "/.well-known/openid-configuration") {
        if (mode === "bad-discovery") {
          res.writeHead(500).end();
          return;
        }
        if (mode === "missing-jwks-uri") {
          res.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify({}));
          return;
        }
        res.writeHead(200, { "Content-Type": "application/json" }).end(
          JSON.stringify({
            issuer: baseUrl,
            jwks_uri: `${baseUrl}/jwks.json`,
          }),
        );
        return;
      }
      if (req.url === "/jwks.json") {
        jwksHits += 1;
        if (mode === "bad-jwks") {
          res.writeHead(503).end();
          return;
        }
        res
          .writeHead(200, { "Content-Type": "application/json" })
          .end(JSON.stringify({ keys: [rsaJwk, ecJwk, { kty: "RSA" }] }));
        return;
      }
      res.writeHead(404).end();
    });

    await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
    const addr = server.address() as AddressInfo;
    const authority = `http://127.0.0.1:${addr.port}`;

    const signRs256 = (payload: Record<string, unknown>, kid = "rsa-key-1", alg = "RS256"): string => {
      const header = Buffer.from(JSON.stringify({ alg, typ: "JWT", kid })).toString("base64url");
      const body = Buffer.from(JSON.stringify(payload)).toString("base64url");
      const signer = createSign("RSA-SHA256");
      signer.update(`${header}.${body}`);
      const sig = signer.sign(rsaPair.privateKey).toString("base64url");
      return `${header}.${body}.${sig}`;
    };

    const signEs256 = (payload: Record<string, unknown>): string => {
      const header = Buffer.from(JSON.stringify({ alg: "ES256", typ: "JWT", kid: "ec-key-1" })).toString(
        "base64url",
      );
      const body = Buffer.from(JSON.stringify(payload)).toString("base64url");
      const signer = createSign("SHA256");
      signer.update(`${header}.${body}`);
      const sig = signer.sign({ key: ecPair.privateKey, dsaEncoding: "ieee-p1363" }).toString("base64url");
      return `${header}.${body}.${sig}`;
    };

    try {
      const nowSec = Math.floor(Date.now() / 1000);
      const baseOidc = {
        authority,
        audience: "modular-monolith-web",
        requireHttpsMetadata: false,
        autoProvisionUsers: true,
        identityClaimType: "sub",
        emailClaimType: "email",
        firstNameClaimType: "given_name",
        lastNameClaimType: "family_name",
        fullNameClaimType: "name",
      };

      // RequireHttpsMetadata=true rejects http:// authority
      const strictHttpsVerifier = new OidcJwtVerifier({ ...baseOidc, requireHttpsMetadata: true });
      assert.equal(
        await strictHttpsVerifier.verifyToken(
          signRs256({ sub: "x", iss: authority, aud: "modular-monolith-web", exp: nowSec + 300 }),
        ),
        null,
      );

      const verifier = new OidcJwtVerifier(baseOidc);

      // Valid RS256 with string aud
      const rsToken = signRs256({
        sub: "ext-user-1",
        email: "ext@example.com",
        iss: authority,
        aud: "modular-monolith-web",
        nbf: nowSec - 10,
        exp: nowSec + 300,
      });
      const rsClaims = await verifier.verifyToken(rsToken);
      assert.equal(rsClaims?.sub, "ext-user-1");

      // Valid ES256 with array aud (uses cached JWKS)
      const esToken = signEs256({
        sub: "ext-user-2",
        iss: authority,
        aud: ["other", "modular-monolith-web"],
        exp: nowSec + 300,
      });
      const esClaims = await verifier.verifyToken(esToken);
      assert.equal(esClaims?.sub, "ext-user-2");
      assert.equal(jwksHits, 1, "JWKS should be cached after initial discovery");

      // Invalid audience array / missing audience / future nbf / tampered / unknown kid / unsupported alg / malformed
      assert.equal(
        await verifier.verifyToken(
          signRs256({ sub: "x", iss: authority, aud: ["wrong"], exp: nowSec + 300 }),
        ),
        null,
      );
      assert.equal(
        await verifier.verifyToken(signRs256({ sub: "x", iss: authority, exp: nowSec + 300 })),
        null,
      );
      assert.equal(
        await verifier.verifyToken(
          signRs256({ sub: "x", iss: authority, aud: "modular-monolith-web", nbf: nowSec + 600, exp: nowSec + 900 }),
        ),
        null,
      );
      assert.equal(await verifier.verifyToken(`${rsToken}x`), null);
      assert.equal(
        await verifier.verifyToken(
          signRs256({ sub: "x", iss: authority, aud: "modular-monolith-web", exp: nowSec + 300 }, "unknown-kid"),
        ),
        null,
      );
      assert.equal(
        await verifier.verifyToken(
          signRs256({ sub: "x", iss: authority, aud: "modular-monolith-web", exp: nowSec + 300 }, "rsa-key-1", "HS256"),
        ),
        null,
      );
      // Missing exp claim must be rejected
      assert.equal(
        await verifier.verifyToken(signRs256({ sub: "x", iss: authority, aud: "modular-monolith-web" })),
        null,
      );
      assert.equal(await verifier.verifyToken("bad.token"), null);
      assert.equal(await verifier.verifyToken("a..b"), null);
      assert.equal(await verifier.verifyToken("!!!.!!!.!!!"), null);

      // Empty authority and error responses on fresh verifiers
      const noAuthVerifier = new OidcJwtVerifier({ ...baseOidc, authority: "" });
      assert.equal(await noAuthVerifier.verifyToken(rsToken), null);

      mode = "bad-discovery";
      assert.equal(await new OidcJwtVerifier(baseOidc).verifyToken(rsToken), null);

      mode = "missing-jwks-uri";
      assert.equal(await new OidcJwtVerifier(baseOidc).verifyToken(rsToken), null);

      mode = "bad-jwks";
      assert.equal(await new OidcJwtVerifier(baseOidc).verifyToken(rsToken), null);
    } finally {
      server.close();
    }
  });

  it("extractExternalIdentity and readClaimString cover all claim fallbacks", () => {
    const oidc = {
      authority: "https://idp.example.com",
      audience: "modular_monolith",
      requireHttpsMetadata: true,
      autoProvisionUsers: true,
      identityClaimType: "sub",
      emailClaimType: "email",
      firstNameClaimType: "given_name",
      lastNameClaimType: "family_name",
      fullNameClaimType: "name",
    };

    assert.equal(extractExternalIdentity({}, oidc), null);
    assert.equal(readClaimString({ sub: "   " }, "sub"), null);
    assert.equal(readClaimString({ customNum: 123 }, "customNum"), null);

    const direct = extractExternalIdentity(
      { iss: oidc.authority, sub: "id-1", email: "Jane@Example.COM", given_name: "Jane", family_name: "Doe" },
      oidc,
    );
    assert.deepEqual(direct, {
      identityId: "oidc:20794e8ca4d9258efa0c398c9a16c90fc599a16ee7a5a282987a4148abd6709a",
      email: "jane@example.com",
      firstName: "Jane",
      lastName: "Doe",
    });

    const fromFullName = extractExternalIdentity(
      { iss: oidc.authority, sub: "oid-2", preferred_username: "john.smith@corp.io", name: "John Smith" },
      oidc,
    );
    assert.deepEqual(fromFullName, {
      identityId: "oidc:23241add5b9dcf9b045f3eb44418b3e8596217766af6348b58a9bf5c03f5a092",
      email: "john.smith@corp.io",
      firstName: "John",
      lastName: "Smith",
    });

    const fromSingleName = extractExternalIdentity(
      { iss: oidc.authority, sub: "id-3", upn: "solo@corp.io", name: "Cher" },
      oidc,
    );
    assert.deepEqual(fromSingleName, {
      identityId: "oidc:cd30c2972cf407e324198de06e0ea3dae903e328abfff81a96d54d19b8c33b66",
      email: "solo@corp.io",
      firstName: "Cher",
      lastName: "User",
    });

    const fromFallbackEmail = extractExternalIdentity({ iss: oidc.authority, sub: "ext-99" }, oidc);
    const secondIssuer = extractExternalIdentity({ iss: "https://second.example.test", sub: "ext-99" }, oidc);
    assert.notEqual(secondIssuer?.email, fromFallbackEmail?.email);
    assert.deepEqual(fromFallbackEmail, {
      identityId: "oidc:27f9cd6387d00f7f9c6226789d11c2b67c2ad538792bde4a83256d2835981f95",
      email: "27f9cd6387d00f7f9c6226789d11c2b67c2ad538792bde4a83256d2835981f95@external.idp.local",
      firstName: "27f9cd6387d00f7f9c6226789d11c2b67c2ad538792bde4a83256d2835981f95",
      lastName: "User",
    });
  });

  it("Parses database connections and loads AppConfig with all env overrides", () => {
    assert.throws(() => parseDatabaseConnection("   "), /empty/);

    const urlCfg = parseDatabaseConnection("postgres://modular_monolith:secret@db-host:5432/modular_monolith_db");
    assert.equal(urlCfg.connectionString, "postgres://modular_monolith:secret@db-host:5432/modular_monolith_db");

    const pgUrlCfg = parseDatabaseConnection("postgresql://modular_monolith:secret@db-host:5432/modular_monolith_db");
    assert.equal(pgUrlCfg.connectionString, "postgresql://modular_monolith:secret@db-host:5432/modular_monolith_db");

    const adoCfg = parseDatabaseConnection(
      "Server=pg;Initial Catalog=modular_monolith2;UID=u1;PWD=p1;SSL Mode=Require;InvalidSegment;;",
    );
    assert.equal(adoCfg.host, "pg");
    assert.equal(adoCfg.port, 5432);
    assert.equal(adoCfg.database, "modular_monolith2");
    assert.equal(adoCfg.user, "u1");
    assert.equal(adoCfg.password, "p1");
    assert.equal(adoCfg.sslMode, "require");

    // Outside Development, missing or placeholder JWT secret must fail fast
    assert.throws(() => loadAppConfig({}), /at least 64 bytes/);
    assert.throws(
      () =>
        loadAppConfig({
          Jwt__SecretKey:
            "modular-monolith-local-development-jwt-signing-key-do-not-use-in-production-64b!",
        }),
      /development or placeholder secret/,
    );
    assert.equal(isKnownInsecureJwtSecret("replace-with-random"), true);

    assert.equal(loadAppConfig({
      ASPNETCORE_ENVIRONMENT: "Production", DATABASE_SEED_DEMO_DATA: "true", JWT_SECRET_KEY: "x".repeat(64),
    }).seedDemoData, false);
    assert.throws(() => loadAppConfig({ AUTH_MODE: "Oidc", AUTH_OIDC_AUTHORITY: "https://issuer.test" }), /Audience/);
    const defaults = loadAppConfig({ ASPNETCORE_ENVIRONMENT: "Development" });
    assert.equal(defaults.port, 8080);
    assert.equal(defaults.workers, 1);
    assert.equal(loadAppConfig({ ASPNETCORE_ENVIRONMENT: "Development", Server__Workers: "6" }).workers, 6);
    assert.equal(defaults.authMode, "LocalJwt");
    assert.equal(defaults.isOidcMode, false);
    assert.equal(defaults.applyMigrationsOnStartup, true);
    assert.equal(defaults.seedDemoData, true);
    assert.equal(defaults.corsAllowedOrigins.length, 4);
    assert.equal(defaults.otel.otlpEndpoint, null);

    const development = { ASPNETCORE_ENVIRONMENT: "Development" };
    for (const off of ["false", "0", "No", "OFF"]) {
      assert.equal(loadAppConfig({ ...development, AUTH_OIDC_AUTO_PROVISION_USERS: off }).oidc.autoProvisionUsers, false, off);
    }
    assert.equal(loadAppConfig({ ...development, Database__ApplyMigrationsOnStartup: "On" }).applyMigrationsOnStartup, true);
    assert.throws(() => loadAppConfig({ ...development, Database__SeedDemoData: "flase" }), /Database__SeedDemoData.*'flase'/);
    assert.throws(() => loadAppConfig({ ...development, PORT: "80a" }), /PORT must be a whole number/);
    assert.throws(() => loadAppConfig({ ...development, Outbox__Workers: "four" }), /Outbox__Workers must be a whole number/);
    assert.throws(() => parseDatabaseConnection("Host=pg;Port=notanumber"), /Port in the database connection string/);
    assert.equal(loadAppConfig({ ...development, Authentication__Mode: "", EventBus__Transport: "" }).authMode, "LocalJwt");

    const oidcCfg = loadAppConfig({
      PORT: "9090",
      DATABASE_URL: "postgres://u:p@localhost:5432/db",
      Database__ApplyMigrationsOnStartup: "false",
      Database__SeedDemoData: "0",
      Authentication__Mode: "Oidc",
      Authentication__Oidc__Authority: "https://idp.example.com",
      Authentication__Oidc__Audience: "modular-monolith-api",
      Authentication__Oidc__AutoProvisionUsers: "yes",
      Jwt__SecretKey: "short-allowed-in-oidc",
      Cors__AllowedOrigins__0: "https://console.example.com",
      EventBus__ChannelCapacity: "64",
      EventBus__MaxDeliveryAttempts: "5",
      EventBus__InitialRetryDelayMs: "10",
      OTEL_SERVICE_NAME: "ModularMonolith.Custom",
      OTEL_EXPORTER_OTLP_ENDPOINT: "http://localhost:4318",
    });
    assert.equal(oidcCfg.port, 9090);
    assert.equal(oidcCfg.isOidcMode, true);
    assert.equal(oidcCfg.oidc.requireHttpsMetadata, true);
    assert.equal(oidcCfg.applyMigrationsOnStartup, false);
    assert.equal(oidcCfg.seedDemoData, false);
    assert.deepEqual(oidcCfg.corsAllowedOrigins, ["https://console.example.com"]);
    assert.equal(oidcCfg.otel.otlpEndpoint, "http://localhost:4318");

    const commaCorsCfg = loadAppConfig({
      ASPNETCORE_ENVIRONMENT: "Development",
      CORS_ALLOWED_ORIGINS: "https://a.example.com, https://b.example.com ",
      Database__ApplyMigrationsOnStartup: " ",
      PORT: "",
    });
    assert.deepEqual(commaCorsCfg.corsAllowedOrigins, ["https://a.example.com", "https://b.example.com"]);
    assert.equal(commaCorsCfg.port, 8080);
    assert.equal(commaCorsCfg.applyMigrationsOnStartup, true);

    assert.throws(
      () => loadAppConfig({ Authentication__Mode: "LocalJwt", Jwt__SecretKey: "too-short" }),
      /at least 64 bytes/,
    );
    assert.throws(() => loadAppConfig({ Authentication__Mode: "Oidc" }), /Authority/);
  });
});

describe("Settings and identity providers that are refused", () => {
  it("startup refuses an unknown authentication mode", () => {
    assert.throws(
      () => loadAppConfig({ ASPNETCORE_ENVIRONMENT: "Development", Authentication__Mode: "Saml" }),
      /Authentication:Mode must be LocalJwt or Oidc/,
    );
  });

  it("OIDC fetches nothing over plain HTTP and verifies no token without an issuer and keys", async (t) => {
    let document: Record<string, string> = {};
    const requested: string[] = [];
    t.mock.method(globalThis, "fetch", async (url: string | URL | Request) => {
      requested.push(String(url));
      return Response.json(document);
    });
    const token = [{ alg: "RS256", typ: "JWT", kid: "k1" }, { sub: "ext-1" }]
      .map((part) => Buffer.from(JSON.stringify(part)).toString("base64url"))
      .join(".") + ".c2ln";
    const verify = (authority: string, metadataAddress?: string) =>
      new OidcJwtVerifier({
        ...loadAppConfig({ ASPNETCORE_ENVIRONMENT: "Development" }).oidc,
        authority, audience: "web", requireHttpsMetadata: true,
        ...(metadataAddress === undefined ? {} : { metadataAddress }),
      }).verifyToken(token);

    assert.equal(await verify("http://idp.test"), null);
    assert.equal(await verify("https://idp.test", "http://idp.test/metadata"), null);
    assert.deepEqual(requested, []);
    for (document of [
      { issuer: "https://idp.test", jwks_uri: "http://idp.test/jwks" },
      { issuer: "https://idp.test" },
      { jwks_uri: "https://idp.test/jwks" },
    ]) {
      requested.length = 0;
      assert.equal(await verify("https://idp.test"), null);
      assert.deepEqual(requested, ["https://idp.test/.well-known/openid-configuration"], "no key set was fetched");
    }
  });
});

describe("First administrator configuration", () => {
  it("the first administrator needs both an email and a password, and the password is not trimmed", () => {
    const load = (env: Record<string, string>) => loadAppConfig({ ASPNETCORE_ENVIRONMENT: "Development", ...env }).firstAdmin;
    const unset = { email: "", password: "", oidcSubject: "" };
    assert.deepEqual(load({}), unset);
    assert.deepEqual(load({ FirstAdmin__Email: "", FirstAdmin__Password: "", FirstAdmin__OidcSubject: "" }), unset);

    const email = " owner@example.com ";
    const password = " spaced password ";
    const both = { email: "owner@example.com", password, oidcSubject: "" };
    assert.throws(() => load({ FirstAdmin__Email: email, FirstAdmin__Password: "" }), /configured together/);
    assert.throws(() => load({ FIRST_ADMIN_PASSWORD: password }), /configured together/);
    assert.deepEqual(load({ FirstAdmin__Email: email, FirstAdmin__Password: password }), both);
    assert.deepEqual(load({ FirstAdmin__Email: "", FIRST_ADMIN_EMAIL: email, FirstAdmin__Password: "", FIRST_ADMIN_PASSWORD: password }), both);

    // Oidc mode reads only the subject, so a lone email does not stop the start.
    const oidc = { AUTH_MODE: "Oidc", AUTH_OIDC_AUTHORITY: "https://issuer.test", AUTH_OIDC_AUDIENCE: "api" };
    assert.equal(load({ ...oidc, FirstAdmin__Email: email, FIRST_ADMIN_OIDC_SUBJECT: "auth0|owner" }).oidcSubject, "auth0|owner");
  });
});

describe("Common Application, Telemetry, OTLP, Cache, Presentation & Outbox Primitives", () => {
  it("Domain helpers, Result/Errors, PagedList, validators, and AppError work as expected", async () => {
    const id = newUuid();
    assert.equal(isValidUuid(id), true);
    assert.equal(isValidUuid("not-a-uuid"), false);
    assert.equal(isValidUuid(42), false);
    assert.equal(isValidUuid(` ${id}`), false);
    assert.equal(isValidUuid(`${id} `), false);
    assert.equal(isValidEmail("user@example.com"), true);
    assert.equal(isValidEmail("invalid"), false);
    assert.equal(compactUuidSuffixUpper(id, 12).length, 12);
    assert.equal(formatDateStampUtc(FIXED_NOW), "20261203");
    assert.equal(roundMoney(19.996), 20);
    // Banker's rounding on the decimal digits, never on the binary double.
    assert.equal(roundMoney(12.345), 12.34);
    assert.equal(roundMoney(12.355), 12.36);
    assert.equal(roundMoney(0.125), 0.12);
    assert.equal(roundMoney(2.675), 2.68);
    assert.equal(roundMoney(-1.005), -1);
    assert.equal(roundMoney("1.5e-1"), 0.15);
    assert.equal(roundMoney(1e21), 1e21);
    assert.equal(toCents(4250), 425000n);
    assert.equal(fromCents(-5n), -0.05);
    assert.equal(multiplyMoney(2.68, 3), 8.04);
    assert.equal(sumMoney([0.1, 0.2]), 0.3);
    assert.throws(() => toCents(Number.NaN), RangeError);

    const page1 = createPagedList(["a", "b"], 1, 2, 5);
    assert.equal(page1.hasPreviousPage, false);
    assert.equal(page1.hasNextPage, true);
    const page3 = createPagedList(["e"], 3, 2, 5);
    assert.equal(page3.hasPreviousPage, true);
    assert.equal(page3.hasNextPage, false);

    const valErr = Errors.validation([Errors.validationItem("Code", "Desc")]);
    assert.equal(isValidationError(valErr), true);
    assert.equal(isValidationError(Errors.failure("F", "Fail")), false);
    assert.equal(Errors.nullValue.code, "General.Null");

    const appErr = new AppError("TestOp", Errors.problem("X.Err", "Boom"));
    assert.equal(appErr.operationName, "TestOp");
    assert.match(appErr.message, /TestOp/);
  });

  it("Telemetry traceparent parsing, nested spans, error spans, and OtlpHttpExporter flush", async () => {
    assert.equal(parseTraceParent(null), null);
    assert.equal(parseTraceParent("invalid"), null);
    assert.equal(parseTraceParent("00-00000000000000000000000000000000-0123456789abcdef-01"), null);
    assert.equal(parseTraceParent("00-0123456789abcdef0123456789abcdef-0000000000000000-01"), null);

    const validTp = "00-0123456789abcdef0123456789abcdef-0123456789abcdef-01";
    const parsed = parseTraceParent(validTp);
    assert.equal(parsed?.traceId, "0123456789abcdef0123456789abcdef");

    const rootCtx = createTraceContext(validTp);
    assert.equal(rootCtx.parentSpanId, "0123456789abcdef");
    const orphanChild = createChildTraceContext(null);
    assert.equal(orphanChild.parentSpanId, null);

    type ExportedSpan = { traceId: string; spanId: string; parentSpanId: string; name: string; kind: number; status: { code: number; message: string } };
    const spans: ExportedSpan[] = [];
    const otlpServer = http.createServer((req, res) => {
      const chunks: Buffer[] = [];
      req.on("data", (chunk: Buffer) => chunks.push(chunk));
      req.on("end", () => {
        if (req.url === "/v1/traces") {
          const body = JSON.parse(Buffer.concat(chunks).toString("utf8")) as { resourceSpans: { scopeSpans: { spans: ExportedSpan[] }[] }[] };
          spans.push(...body.resourceSpans.flatMap((r) => r.scopeSpans.flatMap((scope) => scope.spans)));
        }
        res.writeHead(200).end();
      });
    });
    await new Promise<void>((resolve) => otlpServer.listen(0, "127.0.0.1", resolve));
    const port = (otlpServer.address() as AddressInfo).port;

    const prevExporter: SpanExporter = getSpanExporter();
    const otlpExporter = new OtlpHttpExporter(`http://127.0.0.1:${port}/`, "ModularMonolith.Test");
    setSpanExporter(otlpExporter);

    try {
      await runWithSpan(
        "outer",
        "SERVER",
        { strAttr: "ok", intAttr: 42, dblAttr: 3.14, boolAttr: true },
        async () => {
          assert.ok(getCurrentTraceContext());
          assert.ok(getCurrentTraceParent());
          await runWithSpan("inner-child", "INTERNAL", {}, async () => {
            return "done";
          });
        },
        validTp,
      );

      await assert.rejects(
        () =>
          runWithSpan("failing-span", "CLIENT", {}, async () => {
            throw new Error("simulated-span-error");
          }),
        /simulated-span-error/,
      );

      await otlpExporter.shutdown();
      const span = (name: string): ExportedSpan => {
        const found = spans.filter((s) => s.name === name);
        assert.equal(found.length, 1, name);
        return found[0]!;
      };
      const outer = span("outer");
      const inner = span("inner-child");
      const failing = span("failing-span");
      assert.deepEqual([outer.traceId, outer.parentSpanId, outer.kind], [rootCtx.traceId, rootCtx.parentSpanId, 2]);
      assert.deepEqual([inner.traceId, inner.parentSpanId, inner.status.code], [outer.traceId, outer.spanId, 1]);
      assert.deepEqual([failing.kind, failing.status], [3, { code: 2, message: "simulated-span-error" }]);
    } finally {
      setSpanExporter(prevExporter);
      otlpServer.close();
    }
  });

  it("OtlpHttpExporter starts no flush per span while the collector has not answered", async () => {
    const waiting: http.ServerResponse[] = [];
    let slow = true;
    const collector = http.createServer((req, res) => {
      req.resume().on("end", () => void (slow ? waiting.push(res) : res.end()));
    });
    await new Promise<void>((resolve) => collector.listen(0, "127.0.0.1", resolve));
    const exporter = new OtlpHttpExporter(`http://127.0.0.1:${(collector.address() as AddressInfo).port}`, "ModularMonolith.Test");
    const flush = mock.method(exporter, "flush");
    try {
      for (let i = 0; i < 1000; i += 1) {
        exporter.exportSpan({
          traceId: "0123456789abcdef0123456789abcdef",
          spanId: "0123456789abcdef",
          parentSpanId: null,
          name: "slow collector",
          kind: "SERVER",
          startTimeUnixNano: 1n,
          endTimeUnixNano: 2n,
          attributes: {},
          statusCode: "OK",
        });
      }
      assert.equal(flush.mock.callCount(), 1);
    } finally {
      slow = false;
      waiting.forEach((res) => res.end());
      await exporter.shutdown();
      collector.close();
    }
  });

  it("shares one flush under backpressure and drains logs before the trace backlog", async (t) => {
    let release!: () => void;
    const blocked = new Promise<void>((resolve) => { release = resolve; });
    const requests: string[] = [];
    const names: string[] = [];
    t.mock.method(globalThis, "fetch", async (url: string, init: RequestInit) => {
      const path = new URL(url).pathname;
      requests.push(path);
      if (path === "/v1/traces") {
        const body = JSON.parse(String(init.body));
        for (const span of body.resourceSpans[0].scopeSpans[0].spans) names.push(span.name);
      }
      await blocked;
      return new Response();
    });
    const exporter = new OtlpHttpExporter("http://collector", "test", new Metrics());
    const span: RecordedSpan = {
      ...createTraceContext(null), name: "first", kind: "SERVER", attributes: {},
      startTimeUnixNano: 1000n, endTimeUnixNano: 2000n, statusCode: "OK",
    };
    exporter.exportSpan(span);
    const active = exporter.flush();
    for (let i = 0; i < 2100; i++) exporter.exportSpan({ ...span, name: String(i) });
    exporter.exportLog({ severity: "INFO", timeUnixNano: 3000n, message: "waiting", attributes: {}, traceId: null, spanId: null });
    const pending = exporter.flush();
    const shutdown = exporter.shutdown();
    release();
    await shutdown;
    assert.equal(active, pending);
    assert.deepEqual(requests.slice(0, 3), ["/v1/traces", "/v1/logs", "/v1/traces"]);
    assert.deepEqual(names, ["first", ...Array.from({ length: 2048 }, (_, i) => String(i + 52))]);
  });

  it("OtlpHttpExporter sends metrics and trace-correlated logs as OTLP JSON", async () => {
    const received: Array<{ path: string; body: Record<string, unknown> }> = [];
    const sink = http.createServer((req, res) => {
      const chunks: Buffer[] = [];
      req.on("data", (chunk: Buffer) => chunks.push(chunk));
      req.on("end", () => {
        received.push({ path: req.url ?? "", body: JSON.parse(Buffer.concat(chunks).toString("utf8")) as Record<string, unknown> });
        res.writeHead(200).end();
      });
    });
    await new Promise<void>((resolve) => sink.listen(0, "127.0.0.1", resolve));
    const port = (sink.address() as AddressInfo).port;

    const registry = new Metrics();
    const exporter = new OtlpHttpExporter(`http://127.0.0.1:${port}/v1/traces`, "ModularMonolith.Test", registry, 100);
    try {
      const empty = received.length;
      await exporter.exportMetrics();
      assert.equal(received.length, empty, "an empty registry exports nothing");

      registry.add(MetricNames.outboxDispatched, 2, { context: "orders" });
      registry.add(MetricNames.outboxDispatched, 1, { context: "orders" });
      registry.add(MetricNames.outboxFailed, 1);
      registry.add(MetricNames.outboxParked, 1, { context: "orders" });
      registry.record(MetricNames.httpServerRequestDuration, 0.003, { "http.route": "/api/users/me" });
      registry.record(MetricNames.httpServerRequestDuration, 42, { "http.route": "/api/users/me" });

      const tp = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
      await runWithSpan("logs", "INTERNAL", {}, async () => logger.warn("stock is low", { sku: "GPU-1" }), tp);
      logger.error("boom");
      logger.info("info");
      logger.debug("debug");
      for (let i = 0; i < 64; i += 1) {
        logger.info(`bulk ${i}`);
      }
      await exporter.shutdown();
      logger.info("after shutdown, nothing is exported");

      const metricBodies = received.filter((r) => r.path === "/v1/metrics");
      assert.ok(metricBodies.length >= 1);
      const last = metricBodies.at(-1)!.body as { resourceMetrics: Array<{ scopeMetrics: Array<{ metrics: Array<Record<string, any>> }> }> };
      const byName = new Map(last.resourceMetrics[0]!.scopeMetrics[0]!.metrics.map((m) => [m["name"] as string, m]));
      const dispatched = byName.get(MetricNames.outboxDispatched)!;
      assert.equal(dispatched["sum"].isMonotonic, true);
      assert.equal(dispatched["sum"].aggregationTemporality, 2);
      assert.equal(dispatched["sum"].dataPoints[0].asInt, "3");
      assert.equal(byName.get(MetricNames.outboxParked)!["unit"], "{message}");
      const histogram = byName.get(MetricNames.httpServerRequestDuration)!;
      assert.equal(histogram["unit"], "s");
      const point = histogram["histogram"].dataPoints[0];
      assert.equal(point.count, "2");
      assert.equal(point.bucketCounts.length, HTTP_DURATION_BOUNDS.length + 1);
      assert.equal(point.bucketCounts[0], "1");
      assert.equal(point.bucketCounts.at(-1), "1");

      const records = received
        .filter((r) => r.path === "/v1/logs")
        .flatMap((r) => (r.body as { resourceLogs: Array<{ scopeLogs: Array<{ logRecords: Array<Record<string, any>> }> }> }).resourceLogs[0]!.scopeLogs[0]!.logRecords);
      assert.equal(records.length, 68);
      const warn = records[0]!;
      assert.equal(warn["severityText"], "WARN");
      assert.equal(warn["severityNumber"], 13);
      assert.equal(warn["traceId"], "4bf92f3577b34da6a3ce929d0e0e4736");
      assert.equal(warn["body"].stringValue, "stock is low");
      assert.deepEqual(warn["attributes"], [{ key: "sku", value: { stringValue: "GPU-1" } }]);
      assert.equal(records[1]!["severityNumber"], 17);
      assert.equal(records[1]!["traceId"], undefined);
      assert.equal(records[3]!["severityText"], "DEBUG");
    } finally {
      sink.close();
    }
  });

  it("exports a span as an error when its result reports a failure without throwing", async () => {
    const spans: RecordedSpan[] = [];
    const previous = getSpanExporter();
    setSpanExporter({ exportSpan: (span) => void spans.push(span), shutdown: async () => undefined });
    try {
      await runWithSpan("failed", "SERVER", {}, async () => 500, null, (status) => (status >= 500 ? `HTTP ${status}` : undefined));
      await runWithSpan("fine", "SERVER", {}, async () => 200, null, (status) => (status >= 500 ? `HTTP ${status}` : undefined));
    } finally {
      setSpanExporter(previous);
    }
    assert.deepEqual(spans.map((s) => [s.statusCode, s.statusMessage]), [["ERROR", "HTTP 500"], ["OK", undefined]]);
  });

  it("does not restore old permissions if the role changes during a cache miss", async () => {
    const cache = new InMemoryCacheService();
    const key = "auth:permissions:buyer";
    const oldLookup = cache.getOrLoad(key, 60_000, async () => "admin");
    cache.remove(key);
    await oldLookup;
    assert.equal(await cache.getOrLoad(key, 60_000, async () => "buyer"), "buyer");
    assert.equal(await cache.getOrLoad(key, 60_000, async () => assert.fail("cache miss")), "buyer");
  });

  it("readiness reports failed checks without exposing database exceptions", async () => {
    const config = loadAppConfig({ ASPNETCORE_ENVIRONMENT: "Development" });
    const pool = createPgPool(config.database);
    await pool.end();
    const schemaRegistry = new ModuleSchemaRegistry();
    const router = createSystemRouter({
      config, pool, schemaRegistry, eventBusDiagnostics: createEventBus(config.eventBus).diagnostics, outboxProcessors: [],
    });
    const response = await router.request("/ready");
    assert.equal(response.status, 503);
    const { checks } = await response.json() as { checks: { name: string; error: string }[] };
    assert.ok(checks.length > 0);
    for (const check of checks) assert.equal(check.error, "Database readiness check failed.");
  });

  it("InMemoryCacheService TTL, systemClock, SchemaRegistry, and Outbox/Inbox guards", async () => {
    const cache = new InMemoryCacheService();
    assert.equal(cache.get("missing"), undefined);
    cache.set("k1", { v: 1 }, 1000);
    assert.deepEqual(cache.get("k1"), { v: 1 });
    cache.remove("k1");
    assert.equal(cache.get("k1"), undefined);

    cache.set("expiring", "soon", 5);
    await delay(25);
    assert.equal(cache.get("expiring"), undefined);

    const clock = systemClock;
    assert.ok(clock() instanceof Date);

    const registry = new ModuleSchemaRegistry();
    registry.register({ moduleName: "Users", schemaName: "users", dbContext: "UsersDbContext" });
    registry.register({ moduleName: "Catalog", schemaName: "catalog", dbContext: "CatalogDbContext" });
    registry.register({ moduleName: "Users", schemaName: "users", dbContext: "UsersDbContext" });
    assert.deepEqual(
      registry.getModules().map((m) => m.moduleName),
      ["Catalog", "Users"],
    );


    const signal = new OutboxWakeupSignal();
    signal.pulse();
    await signal.waitForSignalOrTimeout(500); // consumes pending pulse immediately
    const waiter = signal.waitForSignalOrTimeout(500);
    signal.pulse();
    await waiter;
    await signal.waitForSignalOrTimeout(10); // fallback timeout

    const tracker = new OutboxActivityTracker();
    assert.equal(tracker.isBusy, false);
    tracker.enterBatch();
    assert.equal(tracker.isBusy, true);
    tracker.exitBatch();
    assert.equal(tracker.isBusy, false);

    const serializer = new OutboxSerializerRegistry();
    serializer.register("Test.Event", (raw) => ({
      id: String(raw["id"]),
      eventType: "Test.Event",
      occurredOnUtc: FIXED_NOW,
    }));
    assert.equal(outboxWireName("Test.Event"), "Event.v1");
    assert.equal(serializer.deserialize("Event.v1", JSON.stringify({ id: "1" })).id, "1");
    // Only the versioned wire name is accepted: no namespaced or unversioned aliases.
    assert.throws(() => serializer.deserialize("Test.Event", "{}"), /Unsupported outbox event type/);
    assert.throws(() => serializer.deserialize("Event", "{}"), /Unsupported outbox event type/);

    // Invalid schema name guards
    await assert.rejects(
      () => insertOutboxMessages({} as never, "BAD SCHEMA", [], signal),
      /Invalid schema name/,
    );
    assert.throws(
      () =>
        new ModuleOutboxProcessor({
          pool: {} as never,
          moduleName: "Bad",
          schemaName: "BAD SCHEMA",
          contextName: "Bad",
          signal,
          serializer,
          activityTracker: tracker,
          handlers: [],
          options: { maxAttempts: 10, retryDelaySeconds: 30 },
        }),
      /Invalid schema name/,
    );
    assert.throws(
      () =>
        createIdempotentIntegrationEventHandler({
          pool: {} as never,
          schemaName: "BAD SCHEMA",
          consumerName: "consumer",
          innerHandler: { handlerTypeName: "H", async handle() {} },
        }),
      /Invalid schema name/,
    );
  });

  it("Common presentation ProblemDetails, parseJsonBody, and requirePermission handle all HTTP cases", async () => {
    assert.equal(toProblemDetails(Errors.validation([Errors.validationItem("A", "B")])).status, 400);
    assert.equal(toProblemDetails(Errors.problem("P", "Prob")).status, 400);
    assert.equal(toProblemDetails(Errors.notFound("NF", "Missing")).status, 404);
    assert.equal(toProblemDetails(Errors.conflict("CF", "Conflict")).status, 409);
    assert.equal(toProblemDetails(Errors.failure("FL", "Fail")).status, 500);

    const app = new Hono<AppHttpEnv>();
    app.onError((err, c) => c.text(err.message, 500));
    app.use("*", async (c, next) => {
      const mode = c.req.header("x-test-auth");
      if (mode === "admin") {
        c.set("principal", {
          userId: newUuid(),
          identityId: "id",
          email: "a@b.io",
          permissions: new Set(["demo:write"]),
        });
      } else if (mode === "viewer") {
        c.set("principal", {
          userId: newUuid(),
          identityId: "id",
          email: "v@b.io",
          permissions: new Set(["demo:read"]),
        });
      }
      await next();
    });

    app.post("/parse", async (c) => {
      const allowEmpty = c.req.query("empty") === "true";
      const parsed = await parseJsonBody<Record<string, unknown>>(
        c,
        { a: "integer", name: "string", price: "number", note: "number?", flag: "boolean", id: "uuid", items: [{ id: "uuid" }] },
        allowEmpty,
      );
      if (parsed.isFailure) {
        return resultProblemResponse(c, parsed);
      }
      return c.json(parsed.value, 200);
    });

    app.get("/guarded", requirePermission("demo:write"), (c) => c.json({ ok: true }, 200));
    app.get("/problem", (c) => problemResponse(c, Errors.conflict("Demo.Conflict", "Already exists")));
    app.get("/bad-result-call", (c) => resultProblemResponse(c, Result.ok("nope")));

    // parseJsonBody cases
    app.post("/secret", async (c) => {
      const parsed = await parseJsonBody(c, { password: "password" });
      return c.body(null, parsed.isSuccess ? 204 : 400);
    });
    assert.equal((await app.request("/secret", { method: "POST", body: '{"password":"a\\u0000b"}' })).status, 204);
    assert.equal((await app.request("/secret", { method: "POST", body: '{"password":"\\ud800"}' })).status, 400);
    const invalidUtf8 = await app.request("/parse", { method: "POST", body: Buffer.from([0x7b, 0x22, 0x6e, 0xff, 0x22, 0x3a, 0x31, 0x7d]) });
    assert.equal(invalidUtf8.status, 400);
    assert.match(await invalidUtf8.text(), /Request\.InvalidJson/);
    const unhyphenated = await app.request("/parse", { method: "POST", body: JSON.stringify({ id: "0190b8a0000070008000000000000001" }) });
    assert.match(await unhyphenated.text(), /Request\.InvalidJson/);
    assert.equal((await app.request("/parse", { method: "POST" })).status, 400);
    assert.equal((await app.request("/parse?empty=true", { method: "POST" })).status, 200);
    assert.equal(
      (await app.request("/parse", { method: "POST", body: "not-json" })).status,
      400,
    );
    assert.equal(
      (await app.request("/parse", { method: "POST", body: "[1,2,3]" })).status,
      400,
    );
    assert.equal(
      (await app.request("/parse", { method: "POST", body: '{"a":1}' })).status,
      200,
    );
    const normalized = await app.request("/parse", {
      method: "POST",
      body: `{"A":2,"NAME":null,"note":null,"flag":true,"items":[{"ID":"${crypto.randomUUID()}"}],"extra":5}`,
    });
    assert.equal(normalized.status, 200);
    const normalizedBody = (await normalized.json()) as Record<string, unknown>;
    assert.equal(normalizedBody["a"], 2);
    assert.equal(normalizedBody["name"], null);
    assert.equal(normalizedBody["extra"], undefined);
    assert.equal((await app.request("/parse", { method: "POST", body: '{"a":2147483647}' })).status, 200);
    assert.equal((await app.request("/parse", { method: "POST", body: '{"a":-2147483648}' })).status, 200);
    assert.equal((await app.request("/parse", { method: "POST", body: '{"name":"\\ud83d\\udce6"}' })).status, 200);
    for (const body of [
      '{"a":1.5}',
      '{"a":2147483648}',
      '{"a":-2147483649}',
      '{"a":1e300}',
      '{"a":null}',
      '{"price":"ten"}',
      '{"name":5}',
      '{"name":"a\\u0000b"}',
      '{"name":"\\ud83d"}',
      '{"name":"\\udce6"}',
      '{"flag":null}',
      '{"id":"not-a-uuid"}',
      '{"items":[null]}',
      '{"items":{}}',
      '{"items":[{"id":7}]}',
    ]) {
      const res = await app.request("/parse", { method: "POST", body });
      const problem = (await res.json()) as { errors: { code: string }[] };
      assert.equal(res.status, 400, body);
      assert.deepEqual(problem.errors.map((e) => e.code), ["Request.InvalidJson"], body);
    }

    // requirePermission cases
    assert.equal((await app.request("/guarded")).status, 401);
    assert.equal(
      (await app.request("/guarded", { headers: { "x-test-auth": "viewer" } })).status,
      403,
    );
    assert.equal(
      (await app.request("/guarded", { headers: { "x-test-auth": "admin" } })).status,
      200,
    );

    const probRes = await app.request("/problem");
    assert.equal(probRes.status, 409);
    assert.match(probRes.headers.get("content-type") ?? "", /problem\+json/);

    const errRes = await app.request("/bad-result-call");
    assert.equal(errRes.status, 500);
    assert.match(await errRes.text(), /Cannot convert a successful Result/);
  });
});

describe("Domain Aggregate Invariants (All 5 Modules)", () => {
  it("Users domain covers Role parsing, external user creation, linking, profile updates, and activation", async () => {
    assert.equal(Role.fromName("Admin")?.name, "Admin");
    assert.equal(Role.fromName("CatalogManager")?.name, "CatalogManager");
    assert.equal(Role.fromName("WarehouseOperator")?.name, "WarehouseOperator");
    assert.equal(Role.fromName("Customer")?.name, "Customer");
    assert.equal(Role.fromName("Unknown"), null);

    assert.equal(
      User.create({
        email: "   ",
        firstName: "A",
        lastName: "B",
        passwordHash: "H",
        initialRole: Role.Customer,
        createdAtUtc: FIXED_NOW,
      }).isFailure,
      true,
    );

    assert.equal(
      User.createFromExternalIdentity({
        identityId: "",
        email: "a@b.io",
        firstName: "A",
        lastName: "B",
        initialRole: Role.Customer,
        createdAtUtc: FIXED_NOW,
      }).isFailure,
      true,
    );
    assert.equal(
      User.createFromExternalIdentity({
        identityId: "ext-1",
        email: "",
        firstName: "A",
        lastName: "B",
        initialRole: Role.Customer,
        createdAtUtc: FIXED_NOW,
      }).isFailure,
      true,
    );

    const extRes = User.createFromExternalIdentity({
      identityId: "ext-1",
      email: "EXT@Example.com",
      firstName: "Ada",
      lastName: "Lovelace",
      initialRole: Role.Customer,
      createdAtUtc: FIXED_NOW,
    });
    assert.equal(extRes.isSuccess, true);
    const user = extRes.value;
    assert.equal(user.passwordHash, null);
    assert.equal(user.identityId, "ext-1");
    assert.equal(user.isActive, true);
    assert.equal(user.createdAtUtc, FIXED_NOW);
    assert.equal(user.roles.length, 1);

    user.clearDomainEvents();
    user.linkExternalIdentity("ext-2");
    assert.equal(user.identityId, "ext-2");
    // No-op profile update raises no event
    user.updateProfile("Ada", "Lovelace", FIXED_NOW);
    assert.equal(user.domainEvents.length, 0);
    // Real profile update raises event
    user.updateProfile("Augusta", "King", FIXED_NOW);
    assert.equal(user.firstName, "Augusta");
    assert.equal(user.lastName, "King");
    assert.equal(user.domainEvents[0]?.eventType, "Users.UserProfileUpdatedDomainEvent");

    // The event goes through the outbox as JSON and is published with the user's email, named as in user-registered.
    const raised = user.domainEvents[0];
    assert.ok(raised);
    const restored = createUsersOutboxSerializer().deserialize(outboxWireName(raised.eventType), JSON.stringify(raised));
    const published: IIntegrationEvent[] = [];
    const capturingBus = { publish: async (event: IIntegrationEvent) => void published.push(event) } as unknown as IEventBus;
    await createUserProfileUpdatedDomainEventHandler({ eventBus: capturingBus }).handle(restored as UserProfileUpdatedDomainEvent);
    assert.deepEqual(published, [{
      id: raised.id,
      eventTypeName: "UserProfileUpdatedIntegrationEvent",
      occurredOnUtc: FIXED_NOW,
      userId: user.id,
      email: "ext@example.com",
      firstName: "Augusta",
      lastName: "King",
    }]);

    user.setSingleRole(Role.Admin);
    assert.equal(user.roles[0]?.name, "Admin");
    user.deactivate();
    assert.equal(user.isActive, false);
    user.activate();
    assert.equal(user.isActive, true);

    assert.equal(UserErrors.notFound("u").type, ErrorType.NotFound);
    assert.equal(UserErrors.invalidRole("X").type, ErrorType.Problem);
    assert.equal(UserErrors.localAuthDisabledRegister.type, ErrorType.Problem);
    assert.equal(UserErrors.localAuthDisabledLogin.type, ErrorType.Problem);
  });

  it("Catalog domain enforces Category & Product lifecycle, pricing, details, and discontinue rules", () => {
    assert.equal(
      Category.create({ slug: "", name: "Test", description: "", createdAtUtc: FIXED_NOW }).isFailure,
      true,
    );
    const catRes = Category.create({
      slug: "Servers",
      name: "Servers",
      description: "Rack nodes",
      createdAtUtc: FIXED_NOW,
    });
    assert.equal(catRes.isSuccess, true);
    const cat = Category.rehydrate({
      id: catRes.value.id,
      slug: catRes.value.slug,
      name: catRes.value.name,
      description: catRes.value.description,
      createdAtUtc: catRes.value.createdAtUtc,
    });
    assert.equal(cat.slug, "servers");
    assert.equal(cat.description, "Rack nodes");

    const zeroPrice = Product.createDraft({
      categoryId: cat.id,
      sku: "sku-1",
      name: "Node",
      description: "Desc",
      unitPrice: Money.of(0),
      currency: "USD",
      weightGrams: 1000,
      createdAtUtc: FIXED_NOW,
    });
    assert.equal(zeroPrice.isFailure, true);

    const draftRes = Product.createDraft({
      categoryId: cat.id,
      sku: "srv-01",
      name: "Blade Node",
      description: "Desc",
      unitPrice: Money.of(1500),
      currency: "",
      weightGrams: 5000,
      createdAtUtc: FIXED_NOW,
    });
    assert.equal(draftRes.isSuccess, true);
    const product = draftRes.value;
    assert.equal(product.sku, "SRV-01");
    assert.equal(product.currency, "USD");
    assert.equal(product.status, "Draft");
    assert.equal(product.categoryId, cat.id);
    assert.equal(product.weightGrams, 5000);

    // Update price while draft emits no domain event
    assert.equal(product.updatePrice(Money.of(1500), FIXED_NOW).isSuccess, true); // same price no-op
    assert.equal(product.updatePrice(Money.of(1550), FIXED_NOW).isSuccess, true);
    assert.equal(product.domainEvents.length, 0);
    assert.equal(product.updatePrice(Money.of(-10), FIXED_NOW).isFailure, true);

    assert.equal(product.updateDetails("Blade Node Pro", "Updated", 5200, FIXED_NOW).isSuccess, true);
    assert.equal(product.publish(FIXED_NOW).isSuccess, true);
    assert.equal(product.publish(FIXED_NOW).isFailure, true); // already published
    assert.equal(product.domainEvents[0]?.eventType, "Catalog.ProductPublishedDomainEvent");

    product.clearDomainEvents();
    assert.equal(product.updatePrice(Money.of(1650), FIXED_NOW).isSuccess, true);
    assert.equal(product.domainEvents[0]?.eventType, "Catalog.ProductPriceUpdatedDomainEvent");

    product.clearDomainEvents();
    assert.equal(product.discontinue(FIXED_NOW).isSuccess, true);
    assert.equal(product.domainEvents[0]?.eventType, "Catalog.ProductDiscontinuedDomainEvent");
    assert.equal(product.discontinue(FIXED_NOW).isFailure, true);
    assert.equal(product.publish(FIXED_NOW).isFailure, true);
    assert.equal(product.updateDetails("X", "Y", 10, FIXED_NOW).isFailure, true);
    assert.equal(product.updatePrice(Money.of(1800), FIXED_NOW).isFailure, true);

    // Draft discontinue raises no event
    const draft2 = Product.createDraft({
      categoryId: cat.id,
      sku: "drf-02",
      name: "Draft 2",
      description: "",
      unitPrice: Money.of(100),
      currency: "EUR",
      weightGrams: 100,
      createdAtUtc: FIXED_NOW,
    });
    assert.equal(draft2.isSuccess, true);
    assert.equal(draft2.value.discontinue(FIXED_NOW).isSuccess, true);
    assert.equal(draft2.value.domainEvents.length, 0);

    // Rehydrated zero-price product cannot publish
    const badPriceRehydrated = Product.rehydrate({
      id: newUuid(),
      categoryId: cat.id,
      sku: "BAD-0",
      name: "Bad",
      description: "",
      unitPrice: Money.of(0),
      currency: "USD",
      weightGrams: 10,
      status: "Draft",
      createdAtUtc: FIXED_NOW,
      updatedAtUtc: FIXED_NOW,
    });
    assert.equal(badPriceRehydrated.publish(FIXED_NOW).isFailure, true);
    assert.equal(CatalogErrors.categoryNotFound("x").type, ErrorType.NotFound);
    assert.equal(CatalogErrors.productNotFound("x").type, ErrorType.NotFound);
    assert.equal(CatalogErrors.duplicateSku("X").type, ErrorType.Conflict);
  });

  it("rejects restocks and adjustments above stock capacity before changing the item", () => {
    const { item } = StockItem.provision({
      productId: newUuid(), sku: "MAX", productName: "Full warehouse",
      initialQuantity: INT32_MAX - 1, reorderThreshold: 1, utcNow: FIXED_NOW,
    });
    assert.ok(item.restock(1, "last", FIXED_NOW).isSuccess);
    for (const result of [item.restock(1, "extra", FIXED_NOW), item.adjust(1, 2, "extra", FIXED_NOW)]) {
      assert.ok(result.isFailure);
      assert.equal(result.error.code, "Inventory.StockCapacityExceeded");
    }
    assert.equal(item.quantityOnHand, INT32_MAX);
    assert.equal(item.reorderThreshold, 1);
  });

  it("Inventory StockItem & StockReservation enforce stock, restock, adjust, reserve, and transitions", () => {
    const zeroProv = StockItem.provision({
      productId: newUuid(),
      sku: "zero-1",
      productName: "Zero",
      initialQuantity: 0,
      reorderThreshold: 1,
      utcNow: FIXED_NOW,
    });
    assert.equal(zeroProv.initialMovement, null);

    const { item, initialMovement } = StockItem.provision({
      productId: newUuid(),
      sku: "gpu-01",
      productName: "Tensor Card",
      initialQuantity: 5,
      reorderThreshold: 2,
      utcNow: FIXED_NOW,
    });
    assert.ok(initialMovement);
    assert.equal(initialMovement.movementType, "InitialStock");
    assert.equal(item.rowXmin, null);

    // Invalid reserve quantity
    assert.equal(item.reserve(0, "ORD-0", FIXED_NOW).isFailure, true);

    const reserveRes = item.reserve(3, "ORD-1001", FIXED_NOW);
    assert.equal(reserveRes.isSuccess, true);
    assert.equal(item.quantityOnHand, 5);
    assert.equal(item.quantityReserved, 3);
    assert.equal(item.availableQuantity, 2);
    assert.equal(item.domainEvents[0]?.eventType, "Inventory.LowStockDetectedDomainEvent");

    const overReserve = item.reserve(3, "ORD-1002", FIXED_NOW);
    assert.equal(overReserve.isFailure, true);
    if (overReserve.isFailure) {
      assert.equal(overReserve.error.type, ErrorType.Conflict);
    }

    // Adjust below reserved fails; valid adjust succeeds
    assert.equal(item.adjust(-3, null, "Cycle count", FIXED_NOW).isFailure, true);
    const adjRes = item.adjust(2, 4, "", FIXED_NOW);
    assert.equal(adjRes.isSuccess, true);
    assert.equal(item.quantityOnHand, 7);
    assert.equal(item.reorderThreshold, 4);

    // Restock validation & success
    assert.equal(item.restock(0, "bad", FIXED_NOW).isFailure, true);
    const restockRes = item.restock(3, "", FIXED_NOW);
    assert.equal(restockRes.isSuccess, true);
    assert.equal(item.quantityOnHand, 10);

    item.commitDispatch(2, "SHP-1001", FIXED_NOW);
    assert.equal(item.quantityOnHand, 8);
    assert.equal(item.quantityReserved, 1);

    item.releaseReservation(1, "ORD-1001", FIXED_NOW);
    assert.equal(item.quantityReserved, 0);

    item.markDiscontinued(FIXED_NOW);
    assert.equal(item.isDiscontinued, true);
    assert.equal(item.restock(5, "PO-1", FIXED_NOW).isFailure, true);

    // StockReservation transitions
    const reserved = StockReservation.createReserved({
      orderId: newUuid(),
      orderNumber: "ORD-1",
      recipientName: "Liam",
      shippingStreet: "1 Main",
      shippingCity: "SF",
      shippingCountry: "USA",
      shippingPostalCode: "94105",
      items: [{ productId: item.productId, sku: item.sku, productName: item.productName, quantity: 1 }],
      utcNow: FIXED_NOW,
    });
    assert.equal(reserved.status, "Reserved");
    assert.equal(reserved.lines.length, 1);
    assert.equal(reserved.markCommitted(FIXED_NOW), true);
    assert.equal(reserved.markCommitted(FIXED_NOW), false);
    assert.equal(reserved.markReleased(FIXED_NOW), false);

    const rejected = StockReservation.createRejected({
      orderId: newUuid(),
      orderNumber: "ORD-2",
      recipientName: "Liam",
      reason: "Out of stock",
      utcNow: FIXED_NOW,
    });
    assert.equal(rejected.status, "Rejected");
    assert.equal(rejected.rejectionReason, "Out of stock");
    assert.equal(InventoryErrors.reservationNotFound("x").type, ErrorType.NotFound);
  });

  it("Orders & Shipments aggregates cover full lifecycles, rejections, cancellations, and guards", () => {
    const customer = Customer.create({
      id: newUuid(),
      email: "  Buyer@Example.com ",
      firstName: "Liam",
      lastName: "O'Connor",
      createdAtUtc: FIXED_NOW,
    });
    assert.equal(customer.fullName, "Liam O'Connor");
    customer.updateName("Liam", "Connor");
    assert.equal(customer.fullName, "Liam Connor");

    assert.equal(
      Order.create({
        customerId: customer.id,
        customerName: customer.fullName,
        customerEmail: customer.email,
        shippingStreet: "100 Market St",
        shippingCity: "San Francisco",
        shippingCountry: "USA",
        shippingPostalCode: "94105",
        currency: "USD",
        lineSnapshots: [],
        utcNow: FIXED_NOW,
      }).isFailure,
      true,
    );

    const orderRes = Order.create({
      customerId: customer.id,
      customerName: customer.fullName,
      recipientName: "Custom Receiver",
      customerEmail: customer.email,
      shippingStreet: "100 Market St",
      shippingCity: "San Francisco",
      shippingCountry: "USA",
      shippingPostalCode: "94105",
      currency: "usd",
      lineSnapshots: [
        { productId: newUuid(), sku: "SRV-1", productName: "Blade", quantity: 2, unitPrice: Money.of(1000) },
      ],
      utcNow: FIXED_NOW,
    });
    assert.equal(orderRes.isSuccess, true);
    const order = orderRes.value;
    const placed = order.domainEvents[0] as OrderPlacedDomainEvent;
    assert.equal(placed.customerName, customer.fullName);
    assert.equal(placed.recipientName, "Custom Receiver");
    assert.equal(order.totalAmount.toString(), "2000.00");
    assert.equal(order.status, "PendingStock");

    assert.match(order.orderNumber, /^ORD-\d{8}-[0-9A-F]{12}$/);
    assert.equal(order.idempotencyKey, null);
    order.confirmStock(FIXED_NOW);
    order.confirmStock(FIXED_NOW); // no-op when already confirmed
    order.rejectNoStock("late", FIXED_NOW); // no-op when already confirmed
    assert.equal(order.status, "Confirmed");

    order.markShipped("DHL", "TRK-999", FIXED_NOW);
    assert.equal(order.status, "Shipped");
    assert.equal(order.carrier, "DHL");
    assert.equal(order.trackingCode, "TRK-999");

    const cancelAfterShip = order.cancel("Too late", FIXED_NOW);
    assert.equal(cancelAfterShip.isFailure, true);
    if (cancelAfterShip.isFailure) {
      assert.equal(cancelAfterShip.error.type, ErrorType.Conflict);
    }

    order.markDelivered(FIXED_NOW);
    assert.equal(order.status, "Delivered");
    order.markShipped("UPS", "TRK-000", FIXED_NOW); // ignored once Delivered
    assert.equal(order.status, "Delivered");

    // Reject and Cancel branches on separate orders
    const rejectedOrder = Order.create({
      customerId: customer.id,
      customerName: customer.fullName,
      customerEmail: customer.email,
      shippingStreet: "1 Main",
      shippingCity: "SF",
      shippingCountry: "USA",
      shippingPostalCode: "94105",
      currency: "USD",
      lineSnapshots: [
        { productId: newUuid(), sku: "SRV-1", productName: "Blade", quantity: 1, unitPrice: Money.of(100) },
      ],
      utcNow: FIXED_NOW,
    });
    assert.equal(rejectedOrder.isSuccess, true);
    rejectedOrder.value.rejectNoStock("Shortage", FIXED_NOW);
    assert.equal(rejectedOrder.value.status, "StockRejected");
    assert.equal(rejectedOrder.value.rejectionReason, "Shortage");

    const cancelOrder = Order.create({
      customerId: customer.id,
      customerName: customer.fullName,
      customerEmail: customer.email,
      shippingStreet: "1 Main",
      shippingCity: "SF",
      shippingCountry: "USA",
      shippingPostalCode: "94105",
      currency: "USD",
      lineSnapshots: [
        { productId: newUuid(), sku: "SRV-1", productName: "Blade", quantity: 1, unitPrice: Money.of(100) },
      ],
      utcNow: FIXED_NOW,
    });
    assert.equal(cancelOrder.isSuccess, true);
    assert.equal(cancelOrder.value.cancel("", FIXED_NOW).isSuccess, true);
    assert.equal(cancelOrder.value.cancellationReason, "Customer requested cancellation");
    assert.equal(OrderErrors.customerNotFound("c").type, ErrorType.NotFound);
    assert.equal(OrderErrors.productUnavailable("p").type, ErrorType.Problem);

    // Shipment transitions
    const shipment = Shipment.create({
      orderId: order.id,
      orderNumber: order.orderNumber,
      recipientName: "Liam O'Connor",
      shippingStreet: "100 Market St",
      shippingCity: "San Francisco",
      shippingCountry: "USA",
      shippingPostalCode: "94105",
      items: [{ productId: newUuid(), sku: "SRV-1", productName: "Blade", quantity: 2 }],
      utcNow: FIXED_NOW,
    });

    assert.equal(shipment.confirmDelivery(FIXED_NOW).isFailure, true);
    assert.equal(shipment.startPicking(FIXED_NOW).isSuccess, true);
    assert.equal(shipment.startPicking(FIXED_NOW).isFailure, true);
    assert.equal(shipment.markPacked(FIXED_NOW).isSuccess, true);
    assert.equal(shipment.markPacked(FIXED_NOW).isFailure, true);
    assert.equal(shipment.dispatch("", null, FIXED_NOW).isSuccess, true);
    assert.equal(shipment.carrier, "DHL Express");
    assert.match(shipment.trackingCode ?? "", /^TRK-[0-9A-F]{12}$/);
    assert.equal(shipment.dispatch("UPS", "TRK-1", FIXED_NOW).isFailure, true);
    assert.equal(shipment.cancelBeforeFulfilment(FIXED_NOW).isFailure, true);
    assert.equal(shipment.confirmDelivery(FIXED_NOW).isSuccess, true);
    // Fulfilment started is raised once, on leaving Pending, before the dispatch and delivery events.
    assert.deepEqual(
      shipment.domainEvents.map((e) => e.eventType),
      [
        "Shipments.ShipmentFulfilmentStartedDomainEvent",
        "Shipments.ShipmentDispatchedDomainEvent",
        "Shipments.ShipmentDeliveredDomainEvent",
      ],
    );
    assert.equal(shipment.status, "Delivered");
    assert.ok(shipment.deliveredAtUtc);
    assert.ok(shipment.dispatchedAtUtc);

    const cancelable = Shipment.create({
      orderId: newUuid(),
      orderNumber: "ORD-C1",
      recipientName: "Liam",
      shippingStreet: "1 Main",
      shippingCity: "SF",
      shippingCountry: "USA",
      shippingPostalCode: "94105",
      items: [],
      utcNow: FIXED_NOW,
    });
    assert.equal(cancelable.cancelBeforeFulfilment(FIXED_NOW).isSuccess, true);
    assert.equal(cancelable.cancelBeforeFulfilment(FIXED_NOW).isSuccess, true); // idempotent
    assert.equal(ShipmentErrors.notFound("s").type, ErrorType.NotFound);
  });
});

describe("Pooled random bytes and PostgreSQL timestamps", () => {
  it("pooled random bytes never repeat across refills and never change after they were handed out", () => {
    const seen = new Set<string>();
    const kept = pooledRandomBytes(16);
    const before = kept.toString("hex");
    for (let i = 0; i < 2_000; i++) {
      const bytes = pooledRandomBytes(16);
      assert.equal(bytes.length, 16);
      seen.add(bytes.toString("hex"));
    }
    assert.equal(seen.size, 2_000);
    assert.equal(kept.toString("hex"), before);
    assert.equal(pooledRandomBytes(10_000).length, 10_000);
  });

  it("timestamps read from PostgreSQL keep their instant and microseconds in every format", () => {
    const parse = pg.types.getTypeParser(pg.types.builtins.TIMESTAMPTZ) as (text: string) => Date;
    for (const [text, iso] of [
      ["2026-12-13 20:14:32.123456+00", "2026-12-13T20:14:32.123456Z"],
      ["2026-12-13 20:14:32.1+00", "2026-12-13T20:14:32.100000Z"],
      ["2026-12-13 20:14:32+00", "2026-12-13T20:14:32.000000Z"],
      ["2026-12-13 21:14:32.123456+01", "2026-12-13T20:14:32.123456Z"],
      ["2026-12-14 01:44:32.000007+05:30", "2026-12-13T20:14:32.000007Z"],
    ] as const) {
      assert.equal(toIsoUtc(parse(text)), iso, text);
    }
  });
});

describe("Review hardening: UUIDv7, trusted proxies, paging, opening stock, cancel/dispatch race", () => {
  it("newUuid is a time-ordered UUIDv7", () => {
    const first = newUuid(1_700_000_000_000);
    const second = newUuid(1_700_000_000_001);
    assert.match(first, /^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/);
    assert.ok(first < second);
    assert.equal(first.slice(0, 13), "018bcfe5-6800");
    assert.equal(compactUuidSuffixUpper(first, 12), first.slice(-12).toUpperCase());
  });

  it("TrustedProxies resolve the rightmost untrusted hop", () => {
    const proxies = TrustedProxies.parse(" 172.16.0.0/12, 10.1.2.3 ,, fd00::/8 ");
    const cases: Array<[string, string | undefined, string]> = [
      ["172.18.0.5", "198.51.100.7, 203.0.113.9, 172.18.0.3", "203.0.113.9"],
      ["127.0.0.1", "203.0.113.9", "203.0.113.9"],
      ["::ffff:172.18.0.5", "203.0.113.9", "203.0.113.9"],
      ["10.1.2.3", "10.1.2.3", "10.1.2.3"],
      ["198.51.100.1", "203.0.113.9", "198.51.100.1"],
      ["172.18.0.5", undefined, "172.18.0.5"],
      ["172.18.0.5", "not-an-ip, 203.0.113.9", "203.0.113.9"],
      ["172.18.0.5", "203.0.113.9, not-an-ip", "172.18.0.5"],
      ["fd00::1", "2001:db8::5", "2001:db8::5"],
    ];
    for (const [peer, forwarded, expected] of cases) {
      assert.equal(proxies.clientIp(peer, forwarded), expected, `peer ${peer}, X-Forwarded-For ${forwarded}`);
    }
    assert.equal(TrustedProxies.parse(undefined).clientIp("10.0.0.1", "203.0.113.9"), "10.0.0.1");
    for (const bad of ["10.0.0.0/99", "not-an-ip", "10.0.0.0/x", "10.0.0.1/", "::1/", "10.0.0.0/8/0", "10.0.0.0/0x0"]) {
      assert.throws(() => TrustedProxies.parse(bad), /ForwardedHeaders__TrustedProxies/);
    }
    assert.throws(() => loadAppConfig({ ASPNETCORE_ENVIRONMENT: "Development", ForwardedHeaders__TrustedProxies: "nope" }));
    const config = loadAppConfig({ ASPNETCORE_ENVIRONMENT: "Development", Outbox__RetentionDays: "0" });
    assert.equal(config.outbox.retentionDays, 0);
  });

  it("paging is clamped and read from the query string", () => {
    assert.deepEqual(normalizePaging(undefined, undefined), { page: 1, pageSize: 25, offset: 0 });
    assert.deepEqual(normalizePaging(0, 500), { page: 1, pageSize: 100, offset: 0 });
    assert.deepEqual(normalizePaging(3, 0), { page: 3, pageSize: 1, offset: 2 });
    const query = new Map([["page", "2"], ["pageSize", "x"]]);
    assert.deepEqual(pagingFromQuery((name) => query.get(name)), { page: 2, pageSize: 25 });
  });

  it("demo opening stock is empty until enabled and only covers demo SKUs", () => {
    const stock = new DemoOpeningStock();
    assert.deepEqual(stock.for("SRV-BLADE-X2"), { quantity: 0, reorderThreshold: 0 });
    stock.enable();
    assert.deepEqual(stock.for(" srv-blade-x2 "), { quantity: 18, reorderThreshold: 5 });
    assert.deepEqual(stock.for("UNKNOWN"), { quantity: 0, reorderThreshold: 0 });
  });

  it("an order cannot be cancelled once fulfilment started; a released hold still commits on dispatch", () => {
    const created = Order.create({
      customerId: newUuid(),
      customerName: "Ada",
      customerEmail: "ada@example.com",
      shippingStreet: "1 Main",
      shippingCity: "London",
      shippingCountry: "UK",
      shippingPostalCode: "N1",
      currency: "GBP",
      lineSnapshots: [{ productId: newUuid(), sku: "SKU-1", productName: "Item", quantity: 1, unitPrice: Money.of(50) }],
      idempotencyKey: " retry-1 ",
      utcNow: FIXED_NOW,
    });
    if (!created.isSuccess) throw new Error("order should be created");
    const order = created.value;
    assert.equal(order.idempotencyKey, "retry-1");
    order.confirmStock(FIXED_NOW);
    order.markFulfilmentStarted(FIXED_NOW);
    order.markFulfilmentStarted(new Date(FIXED_NOW.getTime() + 60_000));
    assert.equal(order.fulfilmentStartedAtUtc, FIXED_NOW);
    const refused = order.cancel("too late", FIXED_NOW);
    if (refused.isSuccess) throw new Error("cancel should be refused");
    assert.equal(refused.error.code, "Orders.FulfilmentStarted");
    assert.equal(order.status, "Confirmed");

    const { item } = StockItem.provision({
      productId: newUuid(), sku: "SKU-R", productName: "Released", initialQuantity: 5, reorderThreshold: 1, utcNow: FIXED_NOW,
    });
    assert.equal(item.reserve(2, "ORD-OTHER", FIXED_NOW).isSuccess, true);
    const movement = item.dispatchReleased(3, "SHP-1", FIXED_NOW);
    assert.equal(item.quantityOnHand, 2);
    assert.equal(item.quantityReserved, 2);
    assert.equal(movement.quantityDelta, -3);
    assert.equal(movement.reference, "Dispatched in shipment SHP-1 after its order was cancelled");
    assert.equal(item.dispatchReleased(10, "SHP-2", FIXED_NOW).quantityDelta, -2);
  });
});

describe("Order saga: shipment events handled in any order", () => {
  const LATER = new Date(FIXED_NOW.getTime() + 60_000);
  const LATEST = new Date(FIXED_NOW.getTime() + 120_000);

  /** A new PendingStock order with its OrderPlaced event already pulled, so later events are the transition's own. */
  function pendingOrder(): Order {
    const created = Order.create({
      customerId: newUuid(),
      customerName: "Ada",
      customerEmail: "ada@example.com",
      shippingStreet: "1 Main",
      shippingCity: "London",
      shippingCountry: "UK",
      shippingPostalCode: "N1",
      currency: "GBP",
      lineSnapshots: [{ productId: newUuid(), sku: "SKU-1", productName: "Item", quantity: 1, unitPrice: Money.of(50) }],
      utcNow: FIXED_NOW,
    });
    if (!created.isSuccess) throw new Error("order should be created");
    created.value.pullDomainEvents();
    return created.value;
  }

  it("delivered before dispatched on a Confirmed order ends Delivered with carrier and tracking code", () => {
    const order = pendingOrder();
    order.confirmStock(FIXED_NOW);

    order.markDelivered(LATER);
    assert.equal(order.status, "Delivered");
    assert.equal(order.carrier, null);
    assert.equal(order.updatedAtUtc, LATER);

    order.markShipped("DHL", "TRK-1", LATEST);
    assert.equal(order.status, "Delivered");
    assert.equal(order.carrier, "DHL");
    assert.equal(order.trackingCode, "TRK-1");
    assert.equal(order.updatedAtUtc, LATEST);
    assert.equal(order.domainEvents.length, 0);
  });

  it("delivered while PendingStock, then dispatched, then confirm stock ends Delivered with carrier and tracking code", () => {
    const order = pendingOrder();

    order.markDelivered(LATER);
    assert.equal(order.status, "Delivered");

    order.markShipped("DHL", "TRK-2", LATER);
    order.confirmStock(LATEST); // the late order-stock-reserved event
    order.rejectNoStock("late", LATEST);
    assert.equal(order.status, "Delivered");
    assert.equal(order.carrier, "DHL");
    assert.equal(order.trackingCode, "TRK-2");
    assert.equal(order.rejectionReason, null);
    assert.equal(order.updatedAtUtc, LATER);
    assert.equal(order.domainEvents.length, 0);
  });

  it("a redelivered dispatched event after delivered keeps the first carrier and tracking code", () => {
    const order = pendingOrder();
    order.confirmStock(FIXED_NOW);

    order.markShipped("DHL", "TRK-3", FIXED_NOW);
    assert.equal(order.status, "Shipped");
    order.markShipped("UPS", "TRK-OTHER", LATER);
    assert.equal(order.carrier, "DHL");
    assert.equal(order.trackingCode, "TRK-3");
    assert.equal(order.updatedAtUtc, FIXED_NOW);
    order.markDelivered(LATER);
    order.markShipped("UPS", "TRK-OTHER", LATEST);

    assert.equal(order.status, "Delivered");
    assert.equal(order.carrier, "DHL");
    assert.equal(order.trackingCode, "TRK-3");
    assert.equal(order.updatedAtUtc, LATER);

    order.markDelivered(LATEST); // a redelivered delivered event
    assert.equal(order.updatedAtUtc, LATER);
  });

  it("fulfilment started while PendingStock blocks cancellation and survives the late confirm stock", () => {
    const order = pendingOrder();

    order.markFulfilmentStarted(LATER);
    assert.equal(order.status, "PendingStock");
    assert.equal(order.fulfilmentStartedAtUtc, LATER);
    assert.equal(order.updatedAtUtc, LATER);

    const refused = order.cancel("too late", LATEST);
    if (refused.isSuccess) throw new Error("cancel should be refused");
    assert.equal(refused.error.code, "Orders.FulfilmentStarted");
    assert.equal(order.status, "PendingStock");

    order.markFulfilmentStarted(LATEST); // a second fulfilment-started event
    assert.equal(order.fulfilmentStartedAtUtc, LATER);
    assert.equal(order.updatedAtUtc, LATER);

    order.confirmStock(LATEST);
    assert.equal(order.status, "Confirmed");
    assert.equal(order.fulfilmentStartedAtUtc, LATER);
    assert.equal(order.domainEvents.length, 0);
  });

  it("Cancelled and StockRejected orders ignore fulfilment started, dispatched and delivered", () => {
    const cancelled = pendingOrder();
    assert.equal(cancelled.cancel("changed my mind", LATER).isSuccess, true);
    cancelled.confirmCancellation(LATER);
    cancelled.pullDomainEvents();

    const rejected = pendingOrder();
    rejected.rejectNoStock("Shortage", LATER);

    for (const [order, status] of [[cancelled, "Cancelled"], [rejected, "StockRejected"]] as const) {
      order.markFulfilmentStarted(LATEST);
      order.markShipped("DHL", "TRK-4", LATEST);
      order.markDelivered(LATEST);

      assert.equal(order.status, status);
      assert.equal(order.fulfilmentStartedAtUtc, null);
      assert.equal(order.carrier, null);
      assert.equal(order.trackingCode, null);
      assert.equal(order.updatedAtUtc, LATER);
      assert.equal(order.domainEvents.length, 0);
    }
  });

  it("fulfilment started after the order left PendingStock and Confirmed is ignored", () => {
    const order = pendingOrder();
    order.confirmStock(FIXED_NOW);
    order.markShipped("DHL", "TRK-5", LATER);

    order.markFulfilmentStarted(LATEST);
    assert.equal(order.fulfilmentStartedAtUtc, null);
    assert.equal(order.updatedAtUtc, LATER);
  });
});

describe("BoundedAsyncChannel & Topic-Routed Event Bus", () => {
  it("buildTopicName handles both suffixed and unsuffixed event names", () => {
    assert.equal(buildTopicName("UserRegisteredIntegrationEvent"), "user-registered");
    assert.equal(buildTopicName("OrderStockReservedIntegrationEvent"), "order-stock-reserved");
    assert.equal(buildTopicName("ShipmentDispatchedIntegrationEvent"), "shipment-dispatched");
    assert.equal(buildTopicName("CustomEvent"), "custom-event");
  });

  it("BoundedAsyncChannel enforces capacity, tryWrite, compaction, waiting reader, and close errors", async () => {
    const clamped = new BoundedAsyncChannel<number>(2);
    assert.equal(clamped.capacity, 16);

    const channel = new BoundedAsyncChannel<number>(2, true);
    assert.equal(channel.closed, false);
    assert.equal(channel.tryWrite(10), true);
    assert.equal(channel.tryWrite(20), true);
    assert.equal(channel.tryWrite(30), false);

    let thirdResolved = false;
    const thirdWritePromise = channel.write(30).then(() => {
      thirdResolved = true;
    });

    await Promise.resolve();
    assert.equal(thirdResolved, false, "Third write must suspend under backpressure when full");
    assert.equal(channel.pendingCount, 3);

    const first = await channel.read();
    assert.equal(first.value, 10);

    await thirdWritePromise;
    assert.equal(thirdResolved, true, "Draining one slot must unblock suspended writer");

    assert.equal((await channel.read()).value, 20);
    assert.equal((await channel.read()).value, 30);

    // Waiting reader fulfilled directly via tryWrite and write
    const readPending1 = channel.read();
    assert.equal(channel.tryWrite(40), true);
    assert.equal((await readPending1).value, 40);

    const readPending2 = channel.read();
    await assert.rejects(() => channel.read(), /single reader/);
    await channel.write(50);
    assert.equal((await readPending2).value, 50);

    // Compaction path (> 64 reads with items still buffered)
    const big = new BoundedAsyncChannel<number>(200);
    for (let i = 0; i < 150; i += 1) {
      await big.write(i);
    }
    for (let i = 0; i < 80; i += 1) {
      assert.equal((await big.read()).value, i);
    }
    big.close();

    // Closing rejects suspended writers and resolves suspended reader
    const closing = new BoundedAsyncChannel<number>(1, true);
    await closing.write(1);
    const blockedWriter = closing.write(2);
    closing.close();
    closing.close(); // idempotent
    assert.equal(closing.closed, true);
    assert.equal(closing.tryWrite(3), false);
    await assert.rejects(() => closing.write(4), /closed/);
    await assert.rejects(() => blockedWriter, /closed while writer was waiting/);
    assert.equal((await closing.read()).value, 1);
    assert.equal((await closing.read()).done, true);
  });

  it("EventBusSubscriptions validates subscriptions and InMemoryEventBus isolates retries and dead-letters", async () => {
    interface AlphaEvent extends IIntegrationEvent {
      readonly eventTypeName: "AlphaTopicIntegrationEvent";
      readonly payload: string;
    }
    interface BetaEvent extends IIntegrationEvent {
      readonly eventTypeName: "BetaTopicIntegrationEvent";
      readonly amount: number;
    }
    interface UnsubscribedEvent extends IIntegrationEvent {
      readonly eventTypeName: "UnsubscribedTopicIntegrationEvent";
    }

    const alphaOneReceived: string[] = [];
    const alphaTwoReceived: string[] = [];
    const betaReceived: number[] = [];
    const flakyRecovered: string[] = [];
    let flakyFailuresRemaining = 2;

    const { bus, subscriptions, diagnostics } = createEventBus({
      transport: "InMemory",
      rabbitMq: { connectionString: "", exchange: "integration-events" },
      consumerConcurrency: 4,
      channelCapacity: 32,
      maxDeliveryAttempts: 2,
      initialRetryDelayMs: 10,
    });
    assert.equal(bus.transportName, "in-memory");
    assert.throws(
      () =>
        subscriptions.subscribe<AlphaEvent>({
          eventTypeName: "AlphaTopicIntegrationEvent",
          name: "   ",
          handler: { handlerTypeName: "Empty", async handle() {} },
        }),
      /Subscription name is required/,
    );

    subscriptions.subscribe<AlphaEvent>({
      eventTypeName: "AlphaTopicIntegrationEvent",
      name: "alpha.one",
      handler: { handlerTypeName: "AlphaConsumerOne", async handle(ev: AlphaEvent) { alphaOneReceived.push(ev.payload); } },
    });
    assert.throws(
      () =>
        subscriptions.subscribe<AlphaEvent>({
          eventTypeName: "AlphaTopicIntegrationEvent",
          name: "ALPHA.ONE",
          handler: { handlerTypeName: "AlphaConsumerOne", async handle() {} },
        }),
      /registered twice/,
    );
    subscriptions.subscribe<AlphaEvent>({
      eventTypeName: "AlphaTopicIntegrationEvent",
      name: "alpha.two",
      handler: { handlerTypeName: "AlphaConsumerTwo", async handle(ev: AlphaEvent) { alphaTwoReceived.push(ev.payload); } },
    });
    subscriptions.subscribe<BetaEvent>({
      eventTypeName: "BetaTopicIntegrationEvent",
      name: "beta.consumer",
      handler: { handlerTypeName: "BetaConsumer", async handle(ev: BetaEvent) { betaReceived.push(ev.amount); } },
    });
    subscriptions.subscribe<AlphaEvent>({
      eventTypeName: "AlphaTopicIntegrationEvent",
      name: "alpha.flaky",
      handler: {
        handlerTypeName: "FlakyAlphaConsumer",
        async handle(ev: AlphaEvent) {
          if (flakyFailuresRemaining > 0) {
            flakyFailuresRemaining -= 1;
            throw new Error("Simulated transient subscriber fault");
          }
          flakyRecovered.push(ev.payload);
        },
      },
    });

    const unsub: UnsubscribedEvent = {
      id: newUuid(),
      eventTypeName: "UnsubscribedTopicIntegrationEvent",
      occurredOnUtc: FIXED_NOW,
    };
    await assert.rejects(() => bus.publish(unsub), /has not started/);

    // Stopping before starting is a no-op
    await bus.stop();
    await bus.start();
    await bus.start(); // idempotent

    assert.throws(
      () =>
        subscriptions.subscribe<BetaEvent>({
          eventTypeName: "BetaTopicIntegrationEvent",
          name: "late.sub",
          handler: { handlerTypeName: "Late", async handle() {} },
        }),
      /after the event bus started/,
    );
    assert.equal(subscriptions.forTopic("alpha-topic").length, 3);
    assert.equal(subscriptions.forTopic("unknown-topic").length, 0);
    const subscriber = subscriptions.forTopic("alpha-topic")[0]!;
    const envelope = { id: newUuid(), eventTypeName: "AlphaTopicIntegrationEvent", occurredOnUtc: FIXED_NOW };
    assert.deepEqual(subscriber.decode(JSON.stringify(envelope)), envelope);
    for (const invalid of [null, {}, unsub, { ...envelope, id: "" }, { ...envelope, occurredOnUtc: "bad" }]) {
      assert.throws(() => subscriber.decode(JSON.stringify(invalid)), /Invalid integration event envelope/);
    }

    try {
      await bus.publish(unsub);

      const alpha: AlphaEvent = {
        id: newUuid(),
        eventTypeName: "AlphaTopicIntegrationEvent",
        occurredOnUtc: FIXED_NOW,
        payload: "order-42",
      };
      // Publish waits for every subscriber and fails when one dead-letters, so the outbox retries the row.
      await assert.rejects(bus.publish(alpha), /dead-lettered event/);
      assert.equal(await diagnostics.waitForIdle(5000), true);

      assert.deepEqual(alphaOneReceived, ["order-42"]);
      assert.deepEqual(alphaTwoReceived, ["order-42"]);
      assert.deepEqual(betaReceived, []);
      assert.deepEqual(flakyRecovered, []);

      const snap1 = await diagnostics.getSnapshot();
      assert.equal(snap1.transport, "in-memory");
      assert.equal(snap1.totalPublished, 2);
      assert.equal(snap1.totalDelivered, 2);
      assert.equal(snap1.totalRetried, 1);
      assert.equal(snap1.totalDeadLettered, 1);
      assert.equal(snap1.activeInFlight, 0);
      assert.equal(JSON.stringify(snap1).includes("Simulated"), false);

      const deadLetters = diagnostics.getDeadLetters();
      assert.equal(deadLetters.length, 1);
      const dl = deadLetters[0]!;
      assert.equal(dl.subscriptionName, "alpha.flaky");
      assert.equal(dl.attempts, 2);

      // A redelivery that dead-letters again keeps the same stable id.
      flakyFailuresRemaining = 2;
      await assert.rejects(bus.publish(alpha), /dead-lettered event/);
      assert.deepEqual(diagnostics.getDeadLetters().map((item) => item.id), [dl.id]);

      assert.deepEqual(await diagnostics.replayDeadLetter(newUuid()), { found: false, error: null });
      // A replay that fails again reports the handler's error and keeps the dead letter under its id.
      flakyFailuresRemaining = 2;
      assert.deepEqual(await diagnostics.replayDeadLetter(dl.id), { found: true, error: "Simulated transient subscriber fault" });
      assert.deepEqual(diagnostics.getDeadLetters().map((item) => item.id), [dl.id]);
      assert.deepEqual(await diagnostics.replayDeadLetter(dl.id), { found: true, error: null });
      assert.equal(await diagnostics.waitForIdle(5000), true);

      assert.deepEqual(flakyRecovered, ["order-42"]);
      assert.deepEqual(alphaOneReceived, ["order-42", "order-42"]);
      assert.equal(diagnostics.getDeadLetters().length, 0);

      // The in-memory bus has no dead-letter queue, so there is nothing to redrive.
      assert.ok((await diagnostics.getSnapshot()).subscriptions.every((s) => s.deadLetterQueueMessages === 0));
      assert.equal(await diagnostics.redrive("alpha.flaky"), 0);
      assert.equal(await diagnostics.redrive("nobody.listens"), null);
    } finally {
      await bus.stop();
    }
  });

  it("the replay and redrive endpoints answer 204, 409, 404 and 503, and need system:manage", async () => {
    interface ReplayedEvent extends IIntegrationEvent {
      readonly eventTypeName: "ReplayedIntegrationEvent";
    }
    let failing = true;
    const createApp = (transport: "InMemory" | "RabbitMq") => {
      // The RabbitMQ bus is never started, so its broker stays unreachable.
      const runtime = createEventBus({
        transport,
        rabbitMq: { connectionString: "amqp://guest:guest@127.0.0.1:1/", exchange: "offline" },
        channelCapacity: 16,
        maxDeliveryAttempts: 1,
        initialRetryDelayMs: 0,
        consumerConcurrency: 1,
      });
      runtime.subscriptions.subscribe<ReplayedEvent>({
        eventTypeName: "ReplayedIntegrationEvent",
        name: "test.dl",
        handler: {
          handlerTypeName: "ReplayedConsumer",
          async handle() {
            if (failing) {
              throw new Error("boom");
            }
          },
        },
      });
      const app = new Hono<AppHttpEnv>();
      app.use("*", async (c, next) => {
        c.set("principal", {
          userId: newUuid(),
          identityId: "id",
          email: "a@b.io",
          permissions: new Set([c.req.header("x-test-permission") ?? "system:manage"]),
        });
        await next();
      });
      app.route(
        "/",
        createSystemRouter({
          pool: {} as never,
          config: {} as never,
          schemaRegistry: new ModuleSchemaRegistry(),
          eventBusDiagnostics: runtime.diagnostics,
          outboxProcessors: [],
        }),
      );
      const post = (path: string, permission = "system:manage") =>
        app.request(`/api/system/event-bus/${path}`, { method: "POST", headers: { "x-test-permission": permission } });
      return { ...runtime, post };
    };

    const memory = createApp("InMemory");
    memory.bus.start();
    try {
      await assert.rejects(
        memory.bus.publish<ReplayedEvent>({ id: newUuid(), eventTypeName: "ReplayedIntegrationEvent", occurredOnUtc: FIXED_NOW }),
        /dead-lettered event/,
      );
      const { id } = memory.diagnostics.getDeadLetters()[0]!;
      const replay = `dead-letters/${id}/replay`;
      assert.equal((await memory.post(replay, "system:read")).status, 403);

      const failedAgain = await memory.post(replay);
      assert.equal(failedAgain.status, 409);
      assert.match(failedAgain.headers.get("Content-Type") ?? "", /^application\/problem\+json/);
      assert.deepEqual(await failedAgain.json(), {
        type: "https://tools.ietf.org/html/rfc7231#section-6.5.8",
        title: "EventBus.ReplayFailed",
        status: 409,
        detail: "The handler failed again: boom",
      });
      assert.deepEqual(memory.diagnostics.getDeadLetters().map((d) => d.id), [id]);

      failing = false;
      assert.equal((await memory.post(replay)).status, 204);
      assert.equal((await memory.post(replay)).status, 404, "a replayed dead letter is gone");

      const redriven = await memory.post("subscriptions/test.dl/redrive");
      assert.equal(redriven.status, 200);
      assert.deepEqual(await redriven.json(), { moved: 0 });
      assert.equal((await memory.post("subscriptions/unknown/redrive")).status, 404);
      assert.equal((await memory.post("subscriptions/test.dl/redrive", "system:read")).status, 403);
    } finally {
      await memory.bus.stop();
    }

    const offline = createApp("RabbitMq");
    const unavailable = await offline.post("subscriptions/test.dl/redrive");
    assert.equal(unavailable.status, 503);
    assert.match(unavailable.headers.get("Content-Type") ?? "", /^application\/problem\+json/);
    assert.deepEqual(await unavailable.json(), {
      type: "https://tools.ietf.org/html/rfc7231#section-6.6.4",
      title: "General.ServiceUnavailable",
      status: 503,
      detail: "The message broker is unavailable. Messages that were not moved are still in the dead-letter queue.",
    });
    assert.equal((await offline.post("subscriptions/unknown/redrive")).status, 404);
    assert.equal((await offline.diagnostics.getSnapshot()).subscriptions[0]!.deadLetterQueueMessages, 0);
  });
});

describe("Parallel saga: outbox workers and consumer concurrency", () => {
  interface Gate {
    readonly promise: Promise<void>;
    readonly open: () => void;
  }
  function gate(): Gate {
    let open!: () => void;
    const promise = new Promise<void>((resolve) => {
      open = resolve;
    });
    return { promise, open };
  }
  /** Fails the test instead of hanging when a latch is never released. */
  function within<T>(promise: Promise<T>, what: string, ms = 5000): Promise<T> {
    let timer!: NodeJS.Timeout;
    const expired = new Promise<never>((_, reject) => {
      timer = setTimeout(() => reject(new Error(`Timed out waiting for ${what}`)), ms);
    });
    return Promise.race([promise, expired]).finally(() => clearTimeout(timer));
  }
  /** Lets every promise that is already resolved run its continuations. */
  const settle = (): Promise<void> => new Promise((resolve) => setImmediate(resolve));

  interface SequencedEvent extends IIntegrationEvent {
    readonly eventTypeName: "SequencedIntegrationEvent";
    readonly seq: number;
  }
  const sequenced = (seq: number): SequencedEvent => ({
    id: newUuid(),
    eventTypeName: "SequencedIntegrationEvent",
    occurredOnUtc: FIXED_NOW,
    seq,
  });

  it("the pool guard caps outbox workers at half of this process's connections", () => {
    const modules = 5;
    // The 64-connection pool of a single process allows 6, so the default of 4 applies.
    assert.equal(effectiveOutboxWorkers(4, 64, modules), 4);
    assert.equal(effectiveOutboxWorkers(8, 64, modules), 6);
    assert.equal(effectiveOutboxWorkers(1, 64, modules), 1);
    // One of six worker processes owns floor(64 / 6) = 10 connections.
    assert.equal(effectiveOutboxWorkers(4, Math.floor(64 / 6), modules), 1);
    assert.equal(effectiveOutboxWorkers(4, 20, modules), 2);
    assert.equal(effectiveOutboxWorkers(4, 29, modules), 2);
    assert.equal(effectiveOutboxWorkers(4, 30, modules), 3);
    assert.equal(effectiveOutboxWorkers(4, 1, modules), 1);
    assert.equal(effectiveOutboxWorkers(4, 64, 16), 2);
    // Values below 1 mean 1.
    assert.equal(effectiveOutboxWorkers(0, 64, modules), 1);
    assert.equal(effectiveOutboxWorkers(-3, 64, modules), 1);
    assert.equal(effectiveOutboxWorkers(4, 64, 0), 4);
  });

  it("retries a failed outbox message soon while it is young", () => {
    // [attempts, age, longest delay, attempts after it, delay], in seconds
    const cases: [number, number, number, number, number][] = [
      [0, 0, 30, 1, 1],
      [0, -60, 30, 1, 1], // clocks of two instances can differ
      [1, 20, 30, 1, 5],
      [1, 44, 30, 2, 11],
      [3, 116, 30, 4, 29],
      [4, 120, 30, 5, 30], // from here on every attempt counts and waits the full delay
      [9, 3600, 30, 10, 30],
      [0, 0, 1, 1, 1],
      [1, 0, 1, 2, 1],
      [1, 0, 0, 2, 0],
    ];
    for (const [attempts, age, longest, expectedAttempts, delaySeconds] of cases) {
      assert.deepEqual(nextOutboxAttempt(attempts, age, longest), { attempts: expectedAttempts, delaySeconds }, `age ${age}`);
    }
  });

  it("Outbox__Workers and EventBus__ConsumerConcurrency default to 4 and never go below 1", () => {
    const env = { ASPNETCORE_ENVIRONMENT: "Development" };
    const defaults = loadAppConfig(env);
    assert.equal(defaults.outbox.workers, 4);
    assert.equal(defaults.eventBus.consumerConcurrency, 4);

    const configured = loadAppConfig({ ...env, Outbox__Workers: "2", EventBus__ConsumerConcurrency: "8" });
    assert.equal(configured.outbox.workers, 2);
    assert.equal(configured.eventBus.consumerConcurrency, 8);

    const tooLow = loadAppConfig({ ...env, Outbox__Workers: "0", EventBus__ConsumerConcurrency: "-2" });
    assert.equal(tooLow.outbox.workers, 1);
    assert.equal(tooLow.eventBus.consumerConcurrency, 1);
  });

  it("OutboxWakeupSignal wakes one idle worker per pulse and runs one fallback timer for all of them", async (t) => {
    t.mock.timers.enable({ apis: ["setTimeout"] });
    const signal = new OutboxWakeupSignal();
    const woken: string[] = [];
    const idle = (name: string): Promise<void> =>
      signal.waitForSignalOrTimeout(2000).then(() => {
        woken.push(name);
      });

    const a = idle("a");
    const b = idle("b");
    const c = idle("c");
    signal.pulse();
    await a;
    await settle();
    assert.deepEqual(woken, ["a"], "a pulse wakes one idle worker, not all of them");

    assert.equal(signal.wakeOne(), true);
    await b;
    await settle();
    assert.deepEqual(woken, ["a", "b"]);

    // The fallback interval started when the first worker went idle and wakes one worker.
    t.mock.timers.tick(2000);
    await c;
    assert.deepEqual(woken, ["a", "b", "c"]);

    // With every worker busy a wake-up for a full batch is dropped, while a commit's pulse is kept.
    assert.equal(signal.wakeOne(), false);
    const d = idle("d");
    const e = idle("e");
    t.mock.timers.tick(1999);
    await settle();
    assert.deepEqual(woken, ["a", "b", "c"]);
    t.mock.timers.tick(1);
    await d;
    await settle();
    assert.deepEqual(woken, ["a", "b", "c", "d"], "one interval wakes one worker");
    t.mock.timers.tick(1999);
    await settle();
    assert.deepEqual(woken, ["a", "b", "c", "d"]);
    t.mock.timers.tick(1);
    await e;

    signal.pulse();
    await idle("f");
    assert.deepEqual(woken, ["a", "b", "c", "d", "e", "f"]);

    // The last idle worker leaving cancels the timer, so the next one waits a whole interval again.
    const g = idle("g");
    t.mock.timers.tick(1500);
    signal.pulse();
    await g;
    const h = idle("h");
    t.mock.timers.tick(1999);
    await settle();
    assert.deepEqual(woken, ["a", "b", "c", "d", "e", "f", "g"]);
    t.mock.timers.tick(1);
    await h;
  });

  it("one subscription handles ConsumerConcurrency deliveries at a time and each publish waits for its own", async () => {
    const concurrency = 4;
    const { bus, subscriptions, diagnostics } = createEventBus({
      transport: "InMemory",
      rabbitMq: { connectionString: "", exchange: "integration-events" },
      channelCapacity: 32,
      maxDeliveryAttempts: 1,
      initialRetryDelayMs: 0,
      consumerConcurrency: concurrency,
    });

    const release = Array.from({ length: concurrency + 1 }, () => gate());
    const started: number[] = [];
    const allSlotsBusy = gate();
    const extraStarted = gate();
    let inFlight = 0;
    let maxInFlight = 0;
    subscriptions.subscribe<SequencedEvent>({
      eventTypeName: "SequencedIntegrationEvent",
      name: "sequenced.concurrent",
      handler: {
        handlerTypeName: "ConcurrentConsumer",
        async handle(ev: SequencedEvent) {
          inFlight += 1;
          maxInFlight = Math.max(maxInFlight, inFlight);
          started.push(ev.seq);
          if (started.length === concurrency) {
            allSlotsBusy.open();
          }
          if (ev.seq === concurrency) {
            extraStarted.open();
          }
          try {
            await release[ev.seq]!.promise;
            if (ev.seq === 1) {
              throw new Error("Simulated poison delivery");
            }
          } finally {
            inFlight -= 1;
          }
        },
      },
    });

    await bus.start();
    try {
      const events = release.map((_, seq) => sequenced(seq));
      const outcome = new Map<number, string>();
      const publishes = events.map((ev) =>
        bus.publish(ev).then(
          () => outcome.set(ev.seq, "handled"),
          () => outcome.set(ev.seq, "dead-lettered"),
        ),
      );

      await within(allSlotsBusy.promise, `${concurrency} deliveries in flight together`);
      await settle();
      assert.deepEqual(started, [0, 1, 2, 3]);
      assert.equal(inFlight, concurrency);
      // The extra delivery waits in the subscription's channel until a slot is free.
      const busy = await diagnostics.getSnapshot();
      assert.equal(busy.activeInFlight, concurrency);
      assert.equal(busy.subscriptions[0]!.pendingMessages, 1);
      assert.equal(outcome.size, 0, "no publish completes before its own delivery is handled");

      release[2]!.open();
      await within(publishes[2]!, "the publish of the released delivery");
      assert.deepEqual([...outcome], [[2, "handled"]]);
      await within(extraStarted.promise, "the queued delivery to take the free slot");
      assert.equal((await diagnostics.getSnapshot()).subscriptions[0]!.pendingMessages, 0);

      // A dead-lettered delivery fails its own publish only.
      release[1]!.open();
      await within(publishes[1]!, "the publish of the poison delivery");
      assert.deepEqual([...outcome], [[2, "handled"], [1, "dead-lettered"]]);

      for (const g of release) {
        g.open();
      }
      await within(Promise.all(publishes), "the remaining publishes");
      assert.deepEqual([...outcome.entries()].sort(([x], [y]) => x - y), [
        [0, "handled"],
        [1, "dead-lettered"],
        [2, "handled"],
        [3, "handled"],
        [4, "handled"],
      ]);
      assert.equal(maxInFlight, concurrency, "never more than ConsumerConcurrency deliveries at once");

      assert.equal(await diagnostics.waitForIdle(5000), true);
      const idle = await diagnostics.getSnapshot();
      assert.equal(idle.totalPublished, concurrency + 1);
      assert.equal(idle.totalDelivered, concurrency);
      assert.equal(idle.totalDeadLettered, 1);
      assert.equal(idle.activeInFlight, 0);
      assert.deepEqual(diagnostics.getDeadLetters().map((d) => d.eventId), [events[1]!.id]);
    } finally {
      for (const g of release) {
        g.open();
      }
      await bus.stop();
    }
  });

  // A subscription that fails every event must not make the outbox wait through its retries on each of them.
  it("a failing subscription gets one attempt per delivery until it succeeds again", async () => {
    const subscriptions = new EventBusSubscriptions();
    let healthy = 0;
    let calls = 0;
    let failing = true;
    const subscribe = (name: string, handle: () => void): void =>
      subscriptions.subscribe<SequencedEvent>({
        eventTypeName: "SequencedIntegrationEvent",
        name,
        handler: { handlerTypeName: name, handle: async () => handle() },
      });
    subscribe("sequenced.healthy", () => { healthy += 1; });
    subscribe("sequenced.failing", () => {
      calls += 1;
      if (failing) {
        throw new Error("Schema unavailable");
      }
    });
    const dispatcher = new SubscriptionDispatcher({ maxDeliveryAttempts: 3, initialRetryDelayMs: 0, consumerConcurrency: 1 });
    const bus = new InMemoryEventBus(subscriptions, dispatcher);
    bus.start();
    const attempts = async (): Promise<number> => {
      calls = 0;
      const published = await bus.publish(sequenced(0)).then(() => true, () => false);
      assert.equal(published, !failing);
      return calls;
    };

    try {
      // One consumer: 20 dead letters in a row make the subscription count as failing.
      for (let i = 0; i < 20; i += 1) {
        assert.equal(await attempts(), 3);
      }
      assert.equal(await attempts(), 1);
      assert.equal(healthy, 21);
      assert.equal(dispatcher.deadLetterList().length, 21);
      assert.equal(dispatcher.deadLetterList().at(-1)!.attempts, 1);

      // RabbitMQ rejects an exhausted message into a queue that only an operator empties, and nobody waits there.
      calls = 0;
      assert.equal(await dispatcher.deliver(subscriptions.byName("sequenced.failing")!, sequenced(0), null, "rabbitmq"), false);
      assert.equal(calls, 3);

      // The first success brings the retries back.
      failing = false;
      assert.equal(await attempts(), 1);
      failing = true;
      assert.equal(await attempts(), 3);
    } finally {
      await bus.stop();
    }
  });

  it("ConsumerConcurrency below 1 means 1: deliveries are handled one at a time in publish order", async () => {
    const { bus, subscriptions } = createEventBus({
      transport: "InMemory",
      rabbitMq: { connectionString: "", exchange: "integration-events" },
      channelCapacity: 32,
      maxDeliveryAttempts: 1,
      initialRetryDelayMs: 0,
      consumerConcurrency: 0,
    });
    const handled: number[] = [];
    let inFlight = 0;
    let maxInFlight = 0;
    subscriptions.subscribe<SequencedEvent>({
      eventTypeName: "SequencedIntegrationEvent",
      name: "sequenced.serial",
      handler: {
        handlerTypeName: "SerialConsumer",
        async handle(ev: SequencedEvent) {
          inFlight += 1;
          maxInFlight = Math.max(maxInFlight, inFlight);
          // Later deliveries get every chance to overtake while this one is suspended.
          await settle();
          handled.push(ev.seq);
          inFlight -= 1;
        },
      },
    });

    await bus.start();
    try {
      await within(Promise.all(Array.from({ length: 20 }, (_, seq) => bus.publish(sequenced(seq)))), "20 serial deliveries");
      assert.deepEqual(handled, Array.from({ length: 20 }, (_, seq) => seq));
      assert.equal(maxInFlight, 1);
    } finally {
      await bus.stop();
    }
  });
});

describe("Shutdown", () => {
  const listen = async (handler: http.RequestListener): Promise<{ server: http.Server; port: number }> => {
    const server = http.createServer(handler).listen(0, "127.0.0.1");
    await new Promise((resolve) => server.once("listening", resolve));
    return { server, port: (server.address() as AddressInfo).port };
  };
  const get = (port: number, agent: http.Agent): Promise<http.IncomingMessage> =>
    new Promise((resolve, reject) => {
      http.get({ port, host: "127.0.0.1", agent }, (res) => res.resume().once("end", () => resolve(res))).once("error", reject);
    });

  it("closes the connection of a client that never stops sending requests, without cutting one off", async () => {
    const { server, port } = await listen((_req, res) => void setTimeout(() => res.end("ok"), 20));
    const agent = new http.Agent({ keepAlive: true, maxSockets: 1 });
    try {
      assert.notEqual((await get(port, agent)).headers.connection, "close");
      const inFlight = get(port, agent);
      await delay(5);
      const started = performance.now();
      const closed = closeServer(server, 5_000);
      assert.equal((await inFlight).statusCode, 200);
      const last = await get(port, agent);
      assert.equal(last.statusCode, 200);
      assert.equal(last.headers.connection, "close");
      await closed;
      assert.ok(performance.now() - started < 2_000, "the busy connection held up the shutdown");
      await assert.rejects(get(port, agent), { code: "ECONNREFUSED" });
    } finally {
      agent.destroy();
      server.closeAllConnections();
    }
  });

  it("lets a slow request finish and then closes its idle connection, or drops it at the deadline", async () => {
    for (const { answerAfterMs, deadlineMs, finishes } of [
      { answerAfterMs: 300, deadlineMs: 5_000, finishes: true },
      { answerAfterMs: 5_000, deadlineMs: 300, finishes: false },
    ]) {
      const { server, port } = await listen((_req, res) => void setTimeout(() => res.end("ok"), answerAfterMs).unref());
      const agent = new http.Agent({ keepAlive: true });
      try {
        const outcome = get(port, agent).then((res) => res.statusCode, () => "dropped");
        await delay(50);
        const started = performance.now();
        await closeServer(server, deadlineMs);
        assert.equal(await outcome, finishes ? 200 : "dropped");
        assert.ok(performance.now() - started < 2_000);
      } finally {
        agent.destroy();
        server.closeAllConnections();
      }
    }
  });
});

describe("Edge hardening: email scan, connection pool, SSL modes, body limit, OIDC refresh, uniqueness, order size", () => {
  it("checks column lengths after Unicode case conversion", () => {
    const product = validateCreateProduct({
      categoryId: newUuid(), sku: "ABC", name: "Product", description: "", unitPrice: Money.of(1),
      weightGrams: 1, publishImmediately: false, currency: "ßxx",
    });
    assert.deepEqual(product.map((e) => e.code), ["Currency.Length"]);
    const shipment = validateDispatchShipment({ shipmentId: newUuid(), carrier: "DHL", trackingCode: "ß".repeat(41) });
    assert.deepEqual(shipment.map((e) => e.code), ["TrackingCode.MaxLength"]);
    const account = validateRegisterUser({
      email: `${"İ".repeat(130)}@example.com`, password: "Password1!", firstName: "A", lastName: "B",
    });
    assert.deepEqual(account.map((e) => e.code), ["Email.MaxLength"]);
  });

  it("accepts an email with one inner @ and checks it in linear time", () => {
    for (const valid of ["user@example.com", "a@b.c.", "user@example", "user@.com", "a b@c.com", "first.last@sub.example.org"]) {
      assert.equal(isValidEmail(valid), true, valid);
    }
    for (const invalid of ["", "   ", "plain", "@example.com", "user@", "a@b@c.com", 7, null]) {
      assert.equal(isValidEmail(invalid), false, String(invalid));
    }

    const started = performance.now();
    const hostile = `${"a@".repeat(200_000)}a`;
    assert.equal(isValidEmail(hostile), false);
    assert.deepEqual(validateLoginUser({ email: hostile, password: "x" }).map((e) => e.code), ["Email.InvalidFormat"]);
    assert.deepEqual(
      validateRegisterUser({ email: hostile, password: "Password1!", firstName: "A", lastName: "B" }).map((e) => e.code),
      ["Email.MaxLength"],
    );
    assert.ok(performance.now() - started < 500, "a long email must not take a quadratic scan");
  });

  it("waits for a database that is not up yet, but not for one that refuses the login", async () => {
    const refused = Object.assign(new Error("connect ECONNREFUSED"), { code: "ECONNREFUSED" });
    const databaseError = (code: string): Error => Object.assign(new pg.DatabaseError("refused", 0, "error"), { code });
    const answering = (...errors: Error[]): { pool: pg.Pool; attempts: () => number } => {
      let attempts = 0;
      const query = async (): Promise<unknown> => {
        const error = errors[attempts++];
        if (error) throw error;
        return { rows: [] };
      };
      return { pool: { query } as unknown as pg.Pool, attempts: () => attempts };
    };

    const late = answering(refused, databaseError("57P03"));
    await waitForDatabase(late.pool);
    assert.equal(late.attempts(), 3);

    const wrongPassword = answering(databaseError("28P01"));
    await assert.rejects(waitForDatabase(wrongPassword.pool), { code: "28P01" });
    assert.equal(wrongPassword.attempts(), 1);

    const never = createPgPool({ host: "127.0.0.1", port: 1, database: "unused", user: "unused" }, 1);
    try {
      await assert.rejects(waitForDatabase(never, 100), { code: "ECONNREFUSED" });
    } finally {
      await never.end();
    }
  });

  it("logs a lost connection on the pool and on a connected client instead of crashing", async () => {
    const pool = createPgPool({ host: "127.0.0.1", port: 1, database: "unused", user: "unused" }, 3);
    try {
      assert.equal(pool.options.connectionTimeoutMillis, DATABASE_CONNECTION_TIMEOUT_MS);
      assert.equal(pool.options.max, 3);
      assert.equal(pool.listenerCount("error"), 1);
      // Without a listener, either emit would throw (and crash the process in production).
      pool.emit("error", new Error("terminating connection due to administrator command"));
      const client = new EventEmitter();
      pool.emit("connect", client);
      assert.equal(client.listenerCount("error"), 1);
      client.emit("error", new Error("Connection terminated unexpectedly"));
    } finally {
      await pool.end();
    }
  });

  it("refuses to start when a process has fewer than two connections per module", () => {
    assert.doesNotThrow(() => requireConnectionsPerModule(10, 5, 6));
    assert.throws(
      () => requireConnectionsPerModule(9, 5, 7),
      /Server__Workers=7 leaves each process 9 of the 64 database connections, but 5 modules need at least 10\. Run at most 6 workers\./,
    );
  });

  it("reads Npgsql and libpq SSL Mode spellings and verifies certificates in the verify modes", () => {
    for (const [raw, mode] of [
      ["Disable", "disable"], ["allow", "disable"], ["Prefer", "disable"], ["Require", "require"], ["require", "require"],
      ["VerifyCA", "verify-ca"], ["verify-ca", "verify-ca"], ["VerifyFull", "verify-full"], ["verify-full", "verify-full"], ["verify_full", "verify-full"],
    ] as const) {
      assert.equal(parseSslMode(raw), mode, raw);
      assert.equal(parseDatabaseConnection(`Host=pg;SSL Mode=${raw}`).sslMode, mode, raw);
    }
    assert.equal(parseDatabaseConnection("Host=pg;sslmode=verify-full").sslMode, "verify-full");
    assert.equal(parseDatabaseConnection("Host=pg").sslMode, "disable");
    assert.deepEqual(parseDatabaseConnection("postgres://u:p@pg/x?sslmode=require&application_name=a"), {
      connectionString: "postgres://u:p@pg/x?application_name=a", sslMode: "require",
    });
    assert.deepEqual(parseDatabaseConnection("postgres://u:p@pg/x?a=b&sslmode=verify-ca"), {
      connectionString: "postgres://u:p@pg/x?a=b", sslMode: "verify-ca",
    });
    assert.deepEqual(parseDatabaseConnection("postgres://u:p@pg/x?sslmode=verify-ca&sslrootcert=/ca.pem"), {
      connectionString: "postgres://u:p@pg/x?sslmode=verify-ca&sslrootcert=/ca.pem&uselibpqcompat=true",
    });
    assert.throws(() => parseDatabaseConnection("postgres://u:p@pg/x?sslmode=sometimes"), /Unsupported SSL Mode/);
    assert.throws(() => parseDatabaseConnection("Host=pg;SSL Mode=Sometimes"), /Unsupported SSL Mode 'Sometimes'/);

    assert.equal(pgSslOptions(undefined), false);
    assert.equal(pgSslOptions("disable"), false);
    assert.deepEqual(pgSslOptions("require"), { rejectUnauthorized: false });
    assert.deepEqual(pgSslOptions("verify-full"), { rejectUnauthorized: true });
    const verifyCa = pgSslOptions("verify-ca") as { rejectUnauthorized: boolean; checkServerIdentity: () => undefined };
    assert.equal(verifyCa.rejectUnauthorized, true);
    assert.equal(verifyCa.checkServerIdentity(), undefined);
  });

  it("answers 413 ProblemDetails for a body over the limit, with or without a Content-Length", async () => {
    const app = new Hono<AppHttpEnv>();
    app.use("*", requestBodyLimit(16));
    app.post("/echo", async (c) => c.text(await c.req.text()));
    assert.equal(MAX_REQUEST_BODY_BYTES, 1024 * 1024);

    const small = await app.request("/echo", { method: "POST", body: "0123456789abcdef" });
    assert.equal(small.status, 200);
    assert.equal(await small.text(), "0123456789abcdef");

    const fits = await app.request("/echo", { method: "POST", body: "x".repeat(16), headers: { "Content-Length": "16" } });
    assert.equal(fits.status, 200);

    const malformed = await app.request("/echo", { method: "POST", body: "x", headers: { "Content-Length": "abc" } });
    assert.equal(malformed.status, 200);

    const declared = await app.request("/echo", { method: "POST", body: "x".repeat(17), headers: { "Content-Length": "17" } });
    assert.equal(declared.status, 413);
    assert.equal(declared.headers.get("content-type"), "application/problem+json; charset=utf-8");
    assert.deepEqual(await declared.json(), {
      type: "https://tools.ietf.org/html/rfc9110#section-15.5.14",
      title: "Request.TooLarge",
      status: 413,
      detail: "The request body must be 16 bytes or fewer.",
    });

    const streamed = new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(new TextEncoder().encode("x".repeat(10)));
        controller.enqueue(new TextEncoder().encode("x".repeat(10)));
        controller.close();
      },
    });
    const chunked = await app.request("/echo", { method: "POST", body: streamed, duplex: "half" } as RequestInit);
    assert.equal(chunked.status, 413);
  });

  it("OIDC shares one discovery, keeps the last good metadata when a refresh fails, and honours the identity claim", async (t) => {
    const rsaPair = generateKeyPairSync("rsa", { modulusLength: 2048 });
    const jwk = { ...rsaPair.publicKey.export({ format: "jwk" }), kid: "k1" };
    let discoveryHits = 0;
    let discoveryUp = true;
    const server = http.createServer((req, res) => {
      const base = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
      if (req.url === "/.well-known/openid-configuration") {
        discoveryHits += 1;
        if (!discoveryUp) {
          res.writeHead(503).end();
          return;
        }
        res.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify({ issuer: base, jwks_uri: `${base}/jwks` }));
        return;
      }
      res.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify({ keys: [jwk] }));
    });
    await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
    const authority = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
    const sign = (payload: Record<string, unknown>): string => {
      const header = Buffer.from(JSON.stringify({ alg: "RS256", typ: "JWT", kid: "k1" })).toString("base64url");
      const body = Buffer.from(JSON.stringify(payload)).toString("base64url");
      const signer = createSign("RSA-SHA256");
      signer.update(`${header}.${body}`);
      return `${header}.${body}.${signer.sign(rsaPair.privateKey).toString("base64url")}`;
    };
    const oidc = {
      authority,
      audience: "api",
      requireHttpsMetadata: false,
      autoProvisionUsers: true,
      identityClaimType: "oid",
      emailClaimType: "email",
      firstNameClaimType: "given_name",
      lastNameClaimType: "family_name",
      fullNameClaimType: "name",
    };

    try {
      const token = sign({ sub: "s-1", oid: "o-1", iss: authority, aud: "api", exp: Math.floor(Date.now() / 1000) + 3600 });
      const verifier = new OidcJwtVerifier(oidc);
      const results = await Promise.all(Array.from({ length: 5 }, () => verifier.verifyToken(token)));
      assert.ok(results.every((claims) => claims?.sub === "s-1"));
      assert.equal(discoveryHits, 1, "concurrent requests share one discovery");

      t.mock.timers.enable({ apis: ["Date"], now: Date.now() });
      t.mock.timers.tick(6 * 60_000);
      discoveryUp = false;
      assert.equal((await verifier.verifyToken(token))?.sub, "s-1", "the last good metadata is kept when a refresh fails");
      assert.equal(discoveryHits, 2);
      assert.equal((await verifier.verifyToken(token))?.sub, "s-1");
      assert.equal(discoveryHits, 2, "a failed refresh is retried only after a delay");
      t.mock.timers.tick(31_000);
      discoveryUp = true;
      assert.equal((await verifier.verifyToken(token))?.sub, "s-1");
      assert.equal(discoveryHits, 3);
      t.mock.timers.reset();

      const warnings = t.mock.method(console, "warn", () => undefined);
      assert.equal(await verifier.verifyToken(`${token}x`), null);
      assert.equal(warnings.mock.callCount(), 0, "a bad token is not a provider failure");
      assert.equal(await new OidcJwtVerifier({ ...oidc, authority: `${authority}/missing`, metadataAddress: `${authority}/down` }).verifyToken(token), null);
      assert.equal(warnings.mock.callCount(), 1);
      const warning = String(warnings.mock.calls[0]?.arguments[0]);
      assert.match(warning, /discovery failed/);
      assert.ok(!warning.includes(token));
    } finally {
      t.mock.timers.reset();
      server.close();
    }

    const hashOf = (subject: string): string => `oidc:${createHash("sha256").update(`${authority}\0${subject}`).digest("hex")}`;
    assert.equal(extractExternalIdentity({ iss: authority, sub: "s-1", oid: "o-1" }, oidc)?.identityId, hashOf("o-1"));
    assert.equal(extractExternalIdentity({ iss: authority, sub: "s-1" }, oidc)?.identityId, hashOf("s-1"));
    assert.equal(extractExternalIdentity({ iss: authority, oid: "o-2" }, { ...oidc, identityClaimType: "uid" })?.identityId, hashOf("o-2"));
    assert.equal(
      extractExternalIdentity({ iss: authority, "http://schemas.xmlsoap.org/ws/2005/05/identity/claims/nameidentifier": "n-1" }, oidc)?.identityId,
      hashOf("n-1"),
    );
    assert.equal(extractExternalIdentity({ iss: authority, sub: "  " }, oidc), null);
  });

  it("recognises a unique violation only on the named index", () => {
    assert.equal(isUniqueViolation({ code: "23505", constraint: "ix_users_email" }, "ix_users_email"), true);
    assert.equal(isUniqueViolation({ code: "23505", constraint: "ix_users_identity_id" }, "ix_users_email"), false);
    assert.equal(isUniqueViolation({ code: "23503", constraint: "ix_users_email" }, "ix_users_email"), false);
    assert.equal(isUniqueViolation(null, "ix_users_email"), false);
    assert.equal(isEmailConflict({ code: "23505", constraint: "ix_users_email" }), true);
    assert.equal(isSkuConflict({ code: "23505", constraint: "ix_products_sku" }), true);
    assert.equal(isCategorySlugConflict({ code: "23505", constraint: "ix_categories_slug" }), true);
    assert.equal(isCategorySlugConflict({ code: "23505", constraint: "ix_products_sku" }), false);
  });

  it("summarises a stock rejection to fit its column and caps an order at 100 lines", () => {
    const few = ["SKU 'A' requested 2 but only 1 available.", "SKU 'B' requested 3 but only 0 available."];
    assert.equal(describeShortages(few), few.join(" "));

    const many = Array.from({ length: 100 }, (_, i) => `SKU 'SKU-${String(i).padStart(8, "0")}' requested 10000 but only 0 available.`);
    const reason = describeShortages(many);
    assert.ok(reason.length <= MAX_REJECTION_REASON_LENGTH);
    assert.ok(reason.startsWith(many[0]!));
    const listed = reason.split("requested").length - 1;
    assert.ok(listed > 1);
    assert.ok(reason.endsWith(` ${100 - listed} more lines cannot be reserved.`), reason);

    assert.ok(describeShortages([many[0]!, "x".repeat(MAX_REJECTION_REASON_LENGTH)]).endsWith(" 1 more line cannot be reserved."));
    assert.equal(describeShortages(["x".repeat(2000), "y"]), "2 order lines cannot be reserved.");

    const line = { productId: newUuid(), quantity: 1 };
    const order = {
      customerId: newUuid(), fallbackEmail: null, fallbackCustomerName: null,
      shippingStreet: "1 Main St", shippingCity: "Springfield", shippingCountry: "US", shippingPostalCode: "12345",
    };
    assert.deepEqual(validatePlaceOrder({ ...order, items: Array.from({ length: MAX_ORDER_LINES }, () => line) }), []);
    const invalidLine = { productId: "", quantity: 0 };
    assert.deepEqual(
      validatePlaceOrder({ ...order, items: Array.from({ length: MAX_ORDER_LINES + 1 }, () => invalidLine) }).map((e) => e.code),
      ["Items.MaxLength"],
    );
    assert.deepEqual(
      validatePlaceOrder({ ...order, items: Array.from({ length: MAX_ORDER_LINES + 1 }, () => line) }).map((e) => e.code),
      ["Items.MaxLength"],
    );
  });

  it("clamps a page number to the int32 range so a huge page is empty, not an error", () => {
    const paging = normalizePaging(1e20, 100);
    assert.equal(paging.page, INT32_MAX);
    assert.equal(paging.offset, (INT32_MAX - 1) * 100);
    assert.ok(Number.isSafeInteger(paging.offset));
    assert.equal(INT32_MIN, -(2 ** 31));
  });
});

describe("Review fixes: exact money, limits and cancellation decided by Shipments", () => {
  const T0 = new Date("2026-03-01T10:00:00.000Z");
  const T1 = new Date("2026-03-01T11:00:00.000Z");

  function order(unitPrice: Money, quantity = 1): Result<Order> {
    return Order.create({
      customerId: newUuid(),
      customerName: "Ada",
      customerEmail: "ada@example.com",
      shippingStreet: "1 Main",
      shippingCity: "London",
      shippingCountry: "UK",
      shippingPostalCode: "N1",
      currency: "GBP",
      lineSnapshots: [{ productId: newUuid(), sku: "SKU-1", productName: "Item", quantity, unitPrice }],
      utcNow: T0,
    });
  }

  function shipment(): Shipment {
    return Shipment.create({
      orderId: newUuid(),
      orderNumber: "ORD-1",
      recipientName: "Ada",
      shippingStreet: "1 Main",
      shippingCity: "London",
      shippingCountry: "UK",
      shippingPostalCode: "N1",
      items: [],
      utcNow: T0,
    });
  }

  it("Money is exact beyond a double and writes its exact decimal to JSON", () => {
    assert.equal(Money.of("12.3450000000000001").toString(), "12.35");
    assert.equal(Money.of("12.345").toString(), "12.34");
    assert.equal(Money.of("90071992547409.93").toString(), "90071992547409.93");
    assert.equal(Money.of("20000000000000000.34").toString(), "20000000000000000.34");
    assert.equal(JSON.stringify({ price: Money.of("90071992547409.93") }), '{"price":90071992547409.93}');
    assert.equal(Money.of("0.005").isPositive, false);
    assert.equal(Money.of("9999999999999999.99").exceedsMoneyColumn, false);
    assert.equal(Money.of("9999999999999999.995").exceedsMoneyColumn, true);
    assert.equal(Money.of("1e400").exceedsMoneyColumn, true);
    assert.equal(Money.of("1e-400").isPositive, false);
    assert.equal(Money.of(`12345${"0".repeat(41)}e-44`).toString(), "12.34");
    assert.equal(Money.of(`0.${"0".repeat(41)}12355e43`).toString(), "12.36");
    assert.equal(Money.of("-1e400").isPositive, false);
    assert.equal(Money.of(2.68).times(3).toString(), "8.04");
    assert.equal(Money.of(Money.zero), Money.zero);
  });

  it("parseJsonBody reads a money field from the JSON number's source text", async () => {
    const app = new Hono<AppHttpEnv>();
    app.post("/", async (c) => {
      const body = await parseJsonBody<{ unitPrice?: Money; quantity?: number }>(c, { unitPrice: "money", quantity: "integer" });
      return body.isSuccess
        ? c.json({ price: body.value.unitPrice?.toString(), quantity: body.value.quantity })
        : c.json({ error: true }, 400);
    });
    const ok = await app.request("/", { method: "POST", body: '{"unitPrice":90071992547409.93,"quantity":3}' });
    assert.deepEqual(await ok.json(), { price: "90071992547409.93", quantity: 3 });
    const rounded = await app.request("/", { method: "POST", body: '{"unitPrice":12.3450000000000001}' });
    assert.deepEqual(await rounded.json(), { price: "12.35" });
    const wrongType = await app.request("/", { method: "POST", body: '{"unitPrice":"12.34"}' });
    assert.equal(wrongType.status, 400);
  });

  it("prices that round to zero or exceed the column are refused", () => {
    const draft = (unitPrice: Money) => Product.createDraft({
      categoryId: newUuid(), sku: "SKU-1", name: "Item", description: "", unitPrice, currency: "USD", weightGrams: 1, createdAtUtc: T0,
    });
    assert.equal(draft(Money.of("0.005")).isFailure, true);
    const tooLarge = draft(Money.of("1e16"));
    assert.equal(tooLarge.isFailure ? tooLarge.error.code : "", "Catalog.PriceTooLarge");
    const exact = draft(Money.of("90071992547409.93"));
    assert.ok(exact.isSuccess);
    assert.equal(exact.value.publish(T1).isSuccess, true);
    const [published] = exact.value.pullDomainEvents();
    const stored = JSON.stringify(published);
    assert.match(stored, /"unitPrice":90071992547409\.93/);
    const restored = createCatalogOutboxSerializer().deserialize("ProductPublishedDomainEvent.v1", stored);
    assert.equal(JSON.stringify(restored), stored);

    const product = draft(Money.of("10"));
    assert.ok(product.isSuccess);
    const update = product.value.updatePrice(Money.of("1e16"), T1);
    assert.equal(update.isFailure ? update.error.code : "", "Catalog.PriceTooLarge");
  });

  it("a line total or order total beyond the column is Orders.AmountTooLarge", () => {
    const line = order(Money.of("5e15"), 2);
    assert.equal(line.isFailure ? line.error.code : "", "Orders.AmountTooLarge");
    const fits = order(Money.of("9999999999999999.99"));
    assert.equal(fits.isSuccess, true);
  });

  it("cancel waits for Shipments: pending, then cancelled or reverted by picking, dispatch or delivery", () => {
    const created = order(Money.of(10));
    assert.ok(created.isSuccess);
    const accepted = created.value;
    accepted.pullDomainEvents();
    assert.equal(accepted.cancel("changed my mind", T1).isSuccess, true);
    assert.equal(accepted.status, "CancellationPending");
    assert.deepEqual(accepted.pullDomainEvents().map((e) => e.eventType), ["Orders.OrderCancelledDomainEvent"]);
    assert.equal(accepted.cancel("again", T1).isSuccess, true);
    assert.equal(accepted.pullDomainEvents().length, 0);
    accepted.confirmStock(T1);
    accepted.rejectNoStock("late", T1);
    assert.equal(accepted.status, "CancellationPending");
    accepted.confirmCancellation(T1);
    assert.equal(accepted.status, "Cancelled");

    for (const refuse of [
      (o: Order) => o.markFulfilmentStarted(T1),
      (o: Order) => o.markShipped("DHL", "TRK-1", T1),
      (o: Order) => o.markDelivered(T1),
    ]) {
      const refused = order(Money.of(10));
      assert.ok(refused.isSuccess);
      refused.value.cancel("changed my mind", T1);
      refuse(refused.value);
      assert.notEqual(refused.value.status, "CancellationPending");
      assert.notEqual(refused.value.status, "Cancelled");
      assert.equal(refused.value.cancellationReason, null);
      refused.value.confirmCancellation(T1);
      assert.notEqual(refused.value.status, "Cancelled");
    }
  });

  it("Shipments accepts a cancellation only before picking starts", () => {
    const none = OrderCancellation.decide(newUuid(), "ORD-1", null, T1);
    assert.deepEqual(none?.domainEvents.map((e) => e.eventType), ["Shipments.OrderCancellationAcceptedDomainEvent"]);

    const pending = shipment();
    assert.notEqual(OrderCancellation.decide(pending.orderId, "ORD-1", pending, T1), null);
    assert.equal(pending.status, "Cancelled");

    const picking = shipment();
    assert.equal(picking.startPicking(T1).isSuccess, true);
    assert.equal(OrderCancellation.decide(picking.orderId, "ORD-1", picking, T1), null);
    assert.equal(picking.status, "Picking");
  });
});
