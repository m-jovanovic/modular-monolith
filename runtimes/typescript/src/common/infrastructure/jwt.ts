import { createHmac, createPublicKey, timingSafeEqual, verify, type webcrypto } from "node:crypto";
import type { ExternalIdentityInfo, JwtProvider } from "../application/index.js";
import { newUuid } from "../domain/index.js";
import type { JwtConfig, OidcConfig } from "./config.js";

type JsonWebKey = webcrypto.JsonWebKey;

function base64UrlEncode(input: Buffer | string): string {
  const buf = typeof input === "string" ? Buffer.from(input, "utf8") : input;
  return buf.toString("base64url");
}

function base64UrlDecodeToBuffer(input: string): Buffer {
  return Buffer.from(input, "base64url");
}

export interface VerifiedJwtClaims {
  readonly [key: string]: unknown;
  readonly sub?: string;
  readonly email?: string;
  readonly iss?: string;
  readonly aud?: string | readonly string[];
  readonly exp?: number;
  readonly nbf?: number;
  readonly iat?: number;
}

export class HmacJwtProvider implements JwtProvider {
  private readonly config: JwtConfig;

  public constructor(config: JwtConfig) {
    this.config = config;
  }

  public createToken(
    userId: string,
    identityId: string,
    email: string,
    roles: readonly string[],
  ): string {
    const nowSeconds = Math.floor(Date.now() / 1000);
    const expSeconds = nowSeconds + this.config.expirationInMinutes * 60;

    const header = {
      alg: "HS256",
      typ: "JWT",
    };

    const payload: Record<string, unknown> = {
      sub: userId,
      nameid: identityId,
      email,
      jti: newUuid(),
      role: roles.length === 1 ? roles[0] : [...roles],
      iss: this.config.issuer,
      aud: this.config.audience,
      iat: nowSeconds,
      nbf: nowSeconds,
      exp: expSeconds,
    };

    const encodedHeader = base64UrlEncode(JSON.stringify(header));
    const encodedPayload = base64UrlEncode(JSON.stringify(payload));
    const signingInput = `${encodedHeader}.${encodedPayload}`;
    const signature = createHmac("sha256", Buffer.from(this.config.secretKey, "utf8"))
      .update(signingInput, "utf8")
      .digest();

    return `${signingInput}.${base64UrlEncode(signature)}`;
  }

  public verifyToken(token: string): VerifiedJwtClaims | null {
    const parts = token.split(".");
    if (parts.length !== 3) {
      return null;
    }
    const [encodedHeader, encodedPayload, encodedSignature] = parts;
    if (!encodedHeader || !encodedPayload || !encodedSignature) {
      return null;
    }

    try {
      const headerJson = JSON.parse(base64UrlDecodeToBuffer(encodedHeader).toString("utf8")) as {
        alg?: string;
      };
      if (headerJson.alg !== "HS256") {
        return null;
      }

      const signingInput = `${encodedHeader}.${encodedPayload}`;
      const expectedSig = createHmac("sha256", Buffer.from(this.config.secretKey, "utf8"))
        .update(signingInput, "utf8")
        .digest();
      const actualSig = base64UrlDecodeToBuffer(encodedSignature);

      if (expectedSig.length !== actualSig.length || !timingSafeEqual(expectedSig, actualSig)) {
        return null;
      }

      const claims = JSON.parse(
        base64UrlDecodeToBuffer(encodedPayload).toString("utf8"),
      ) as VerifiedJwtClaims;

      if (!validateStandardClaims(claims, this.config.issuer, this.config.audience)) {
        return null;
      }

      return claims;
    } catch {
      return null;
    }
  }
}

function validateStandardClaims(
  claims: VerifiedJwtClaims,
  expectedIssuer: string | null,
  expectedAudience: string | null,
): boolean {
  const nowSeconds = Math.floor(Date.now() / 1000);
  const clockSkewSeconds = 30;

  if (typeof claims.exp === "number" && nowSeconds - clockSkewSeconds >= claims.exp) {
    return false;
  }
  if (typeof claims.nbf === "number" && nowSeconds + clockSkewSeconds < claims.nbf) {
    return false;
  }
  if (expectedIssuer && claims.iss !== expectedIssuer) {
    return false;
  }
  if (expectedAudience) {
    if (typeof claims.aud === "string") {
      if (claims.aud !== expectedAudience) {
        return false;
      }
    } else if (Array.isArray(claims.aud)) {
      if (!claims.aud.includes(expectedAudience)) {
        return false;
      }
    } else {
      return false;
    }
  }
  return true;
}

interface CachedJwks {
  readonly issuer: string;
  readonly keys: ReadonlyMap<string, JsonWebKey>;
  readonly expiresAtMs: number;
}

export class OidcJwtVerifier {
  private readonly oidc: OidcConfig;
  private cachedJwks: CachedJwks | null = null;

  public constructor(oidc: OidcConfig) {
    this.oidc = oidc;
  }

  public async verifyToken(token: string): Promise<VerifiedJwtClaims | null> {
    const parts = token.split(".");
    if (parts.length !== 3) {
      return null;
    }
    const [encodedHeader, encodedPayload, encodedSignature] = parts;
    if (!encodedHeader || !encodedPayload || !encodedSignature) {
      return null;
    }

    try {
      const header = JSON.parse(base64UrlDecodeToBuffer(encodedHeader).toString("utf8")) as {
        alg?: string;
        kid?: string;
      };
      const jwks = await this.loadJwks();
      if (!jwks || !header.kid) {
        return null;
      }
      const jwk = jwks.keys.get(header.kid);
      if (!jwk) {
        return null;
      }

      const publicKey = createPublicKey({ key: jwk, format: "jwk" });
      const signingInput = Buffer.from(`${encodedHeader}.${encodedPayload}`, "utf8");
      const signature = base64UrlDecodeToBuffer(encodedSignature);

      const alg = header.alg === "ES256" ? "sha256" : header.alg === "RS256" ? "RSA-SHA256" : null;
      if (!alg) {
        return null;
      }

      const signatureValid = verify(
        alg,
        signingInput,
        header.alg === "ES256" ? { key: publicKey, dsaEncoding: "ieee-p1363" } : publicKey,
        signature,
      );
      if (!signatureValid) {
        return null;
      }

      const claims = JSON.parse(
        base64UrlDecodeToBuffer(encodedPayload).toString("utf8"),
      ) as VerifiedJwtClaims;

      const expectedAudience = this.oidc.audience.length > 0 ? this.oidc.audience : null;
      if (!validateStandardClaims(claims, jwks.issuer, expectedAudience)) {
        return null;
      }
      return claims;
    } catch {
      return null;
    }
  }

  private async loadJwks(): Promise<CachedJwks | null> {
    if (this.cachedJwks && Date.now() < this.cachedJwks.expiresAtMs) {
      return this.cachedJwks;
    }
    if (!this.oidc.authority) {
      return null;
    }
    const base = this.oidc.authority.replace(/\/+$/, "");
    const discoveryResp = await fetch(`${base}/.well-known/openid-configuration`);
    if (!discoveryResp.ok) {
      return null;
    }
    const discovery = (await discoveryResp.json()) as { issuer?: string; jwks_uri?: string };
    if (!discovery.jwks_uri || !discovery.issuer) {
      return null;
    }
    const jwksResp = await fetch(discovery.jwks_uri);
    if (!jwksResp.ok) {
      return null;
    }
    const jwksPayload = (await jwksResp.json()) as {
      keys?: Array<JsonWebKey & { kid?: string }>;
    };
    const keyMap = new Map<string, JsonWebKey>();
    for (const k of jwksPayload.keys ?? []) {
      if (k.kid) {
        keyMap.set(k.kid, k);
      }
    }
    this.cachedJwks = {
      issuer: discovery.issuer,
      keys: keyMap,
      expiresAtMs: Date.now() + 5 * 60_000,
    };
    return this.cachedJwks;
  }
}

export function extractExternalIdentity(
  claims: VerifiedJwtClaims,
  oidc: OidcConfig,
): ExternalIdentityInfo | null {
  const rawIdentity =
    readClaimString(claims, oidc.identityClaimType) ??
    readClaimString(claims, "sub") ??
    readClaimString(claims, "oid");

  if (!rawIdentity) {
    return null;
  }

  const email =
    readClaimString(claims, oidc.emailClaimType) ??
    readClaimString(claims, "preferred_username") ??
    readClaimString(claims, "upn") ??
    readClaimString(claims, "email") ??
    `${rawIdentity}@external.idp.local`;

  let firstName = readClaimString(claims, oidc.firstNameClaimType);
  let lastName = readClaimString(claims, oidc.lastNameClaimType);

  if (!firstName) {
    const fullName = readClaimString(claims, oidc.fullNameClaimType) ?? readClaimString(claims, "name");
    if (fullName) {
      const spaceIdx = fullName.trim().indexOf(" ");
      if (spaceIdx > 0) {
        firstName = fullName.trim().slice(0, spaceIdx);
        lastName = lastName ?? fullName.trim().slice(spaceIdx + 1);
      } else {
        firstName = fullName.trim();
        lastName = lastName ?? "User";
      }
    } else {
      firstName = email.split("@")[0] ?? "User";
      lastName = lastName ?? "User";
    }
  }

  return {
    identityId: rawIdentity.trim(),
    email: email.trim().toLowerCase(),
    firstName: firstName.trim(),
    lastName: lastName && lastName.trim().length > 0 ? lastName.trim() : "User",
  };
}

export function readClaimString(claims: VerifiedJwtClaims, claimName: string): string | null {
  const val = claims[claimName];
  return typeof val === "string" && val.trim().length > 0 ? val.trim() : null;
}
