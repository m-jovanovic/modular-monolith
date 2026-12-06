from __future__ import annotations

import json
import secrets
import time
import urllib.request
from collections.abc import Sequence
from dataclasses import dataclass
from typing import Any
from uuid import UUID, uuid4

import jwt
from argon2 import PasswordHasher as Argon2LibraryHasher
from argon2.exceptions import InvalidHashError, VerificationError, VerifyMismatchError
from argon2.low_level import Type as Argon2Type
from argon2.low_level import hash_secret as argon2_hash_secret


@dataclass(frozen=True)
class ExternalIdentityInfo:
    identity_id: str
    email: str
    first_name: str
    last_name: str


@dataclass(frozen=True)
class PermissionsResponse:
    user_id: UUID
    permissions: frozenset[str]


@dataclass(frozen=True)
class AuthContext:
    user_id: UUID
    identity_id: str
    email: str | None
    permissions: frozenset[str]


class Argon2idPasswordHasher:
    SALT_SIZE = 16
    HASH_SIZE = 32
    MEMORY_KIB = 19_456
    TIME_COST = 2
    PARALLELISM = 1

    def __init__(self) -> None:
        self._argon2 = Argon2LibraryHasher(
            time_cost=self.TIME_COST,
            memory_cost=self.MEMORY_KIB,
            parallelism=self.PARALLELISM,
            hash_len=self.HASH_SIZE,
            salt_len=self.SALT_SIZE,
            type=Argon2Type.ID,
        )

    def hash_password(self, password: str, salt: bytes | None = None) -> str:
        salt_bytes = secrets.token_bytes(self.SALT_SIZE) if salt is None else salt
        encoded = argon2_hash_secret(
            secret=password.encode("utf-8"),
            salt=salt_bytes,
            time_cost=self.TIME_COST,
            memory_cost=self.MEMORY_KIB,
            parallelism=self.PARALLELISM,
            hash_len=self.HASH_SIZE,
            type=Argon2Type.ID,
            version=19,
        )
        return encoded.decode("ascii")

    def verify_password(self, password: str, password_hash: str) -> bool:
        if not password_hash:
            return False
        return self._verify_argon2id_phc(password, password_hash)

    def _verify_argon2id_phc(self, password: str, phc_hash: str) -> bool:
        parts = phc_hash.split("$")
        if len(parts) != 6 or parts[1] != "argon2id" or parts[2] != "v=19":
            return False
        params: dict[str, int] = {}
        for token in parts[3].split(","):
            if "=" not in token:
                return False
            k, v = token.split("=", 1)
            if not v.isdigit():
                return False
            params[k] = int(v)
        m = params.get("m", 0)
        t = params.get("t", 0)
        p = params.get("p", 0)
        if not (8 <= m <= 524_288 and 1 <= t <= 32 and 1 <= p <= 16):
            return False
        try:
            return bool(self._argon2.verify(phc_hash, password))
        except (VerifyMismatchError, VerificationError, InvalidHashError, ValueError):
            return False


_ALLOWED_OIDC_ALGORITHMS: tuple[str, ...] = (
    "RS256",
    "RS384",
    "RS512",
    "PS256",
    "PS384",
    "PS512",
    "ES256",
    "ES384",
    "ES512",
    "EdDSA",
)


class Hs512JwtProvider:
    def __init__(
        self,
        issuer: str,
        audience: str,
        secret_key: str,
        expiration_minutes: int = 480,
    ) -> None:
        self._issuer = issuer
        self._audience = audience
        self._secret_bytes = secret_key.encode("utf-8")
        self._expiration_minutes = expiration_minutes

    def create_token(
        self,
        user_id: UUID,
        identity_id: str,
        email: str,
        roles: Sequence[str],
    ) -> str:
        now_ts = int(time.time())
        payload: dict[str, Any] = {
            "sub": str(user_id),
            "identity_id": identity_id,
            "email": email,
            "roles": list(roles),
            "jti": str(uuid4()),
            "iss": self._issuer,
            "aud": self._audience,
            "iat": now_ts,
            "nbf": now_ts,
            "exp": now_ts + self._expiration_minutes * 60,
        }
        return jwt.encode(payload, self._secret_bytes, algorithm="HS512")

    def verify_token(self, token: str) -> dict[str, Any] | None:
        try:
            decoded = jwt.decode(
                token,
                self._secret_bytes,
                algorithms=["HS512"],
                issuer=self._issuer or None,
                audience=self._audience or None,
                leeway=30,
                options={
                    "require": ["exp", "iss", "aud", "sub"],
                    "verify_exp": True,
                    "verify_nbf": True,
                    "verify_iss": bool(self._issuer),
                    "verify_aud": bool(self._audience),
                },
            )
            return decoded if isinstance(decoded, dict) else None
        except Exception:
            return None


class OidcJwtVerifier:
    def __init__(
        self,
        authority: str,
        audience: str | None = None,
        require_https_metadata: bool = True,
        metadata_address: str | None = None,
    ) -> None:
        self._authority = authority.strip().rstrip("/")
        self._audience = audience.strip() if audience and audience.strip() else None
        self._metadata_address = metadata_address.strip() if metadata_address and metadata_address.strip() else None
        self._require_https = require_https_metadata
        self._issuer: str | None = None
        self._jwks_client: jwt.PyJWKClient | None = None
        self._discovery_expires_at: float = 0.0

    def verify_token(self, token: str) -> dict[str, Any] | None:
        try:
            header = jwt.get_unverified_header(token)
            alg = header.get("alg")
            if not isinstance(alg, str) or alg not in _ALLOWED_OIDC_ALGORITHMS:
                return None

            issuer, jwks_client = self._ensure_discovery()
            if not self._audience:
                return None
            signing_key = jwks_client.get_signing_key_from_jwt(token)

            decoded = jwt.decode(
                token,
                signing_key.key,
                algorithms=[alg],
                issuer=issuer,
                audience=self._audience,
                leeway=30,
                options={
                    "require": ["exp", "iss", "aud", "sub"],
                    "verify_exp": True,
                    "verify_nbf": True,
                    "verify_iss": True,
                    "verify_aud": True,
                },
            )
            return decoded if isinstance(decoded, dict) else None
        except Exception:
            return None

    def _ensure_discovery(self) -> tuple[str, jwt.PyJWKClient]:
        now = time.monotonic()
        if self._issuer is not None and self._jwks_client is not None and now < self._discovery_expires_at:
            return self._issuer, self._jwks_client

        if not self._authority:
            raise ValueError("OIDC authority is not configured.")
        if self._require_https and not self._authority.lower().startswith("https://"):
            raise ValueError("OIDC authority must use HTTPS when RequireHttpsMetadata is enabled.")

        discovery_url = self._metadata_address or f"{self._authority}/.well-known/openid-configuration"
        if self._require_https and not discovery_url.lower().startswith("https://"):
            raise ValueError("OIDC metadata URL must use HTTPS when RequireHttpsMetadata is enabled.")

        with urllib.request.urlopen(discovery_url, timeout=10.0) as resp:
            doc = json.loads(resp.read().decode("utf-8"))

        issuer = str(doc.get("issuer") or "").strip()
        jwks_uri = str(doc.get("jwks_uri") or "").strip()
        if not issuer or not jwks_uri:
            raise ValueError("OIDC discovery document missing issuer or jwks_uri.")
        if self._require_https and not jwks_uri.lower().startswith("https://"):
            raise ValueError("OIDC jwks_uri must use HTTPS when RequireHttpsMetadata is enabled.")

        self._issuer = issuer
        self._jwks_client = jwt.PyJWKClient(jwks_uri, cache_jwk_set=True, lifespan=300, timeout=10)
        self._discovery_expires_at = now + 300.0
        return self._issuer, self._jwks_client


class InMemoryCacheService:
    def __init__(self) -> None:
        self._entries: dict[str, tuple[float, Any]] = {}

    async def get(self, key: str) -> Any | None:
        entry = self._entries.get(key)
        if entry is None:
            return None
        expires_at, val = entry
        if time.monotonic() >= expires_at:
            self._entries.pop(key, None)
            return None
        return val

    async def set(self, key: str, value: Any, ttl_seconds: int = 300) -> None:
        self._entries[key] = (time.monotonic() + ttl_seconds, value)

    async def remove(self, key: str) -> None:
        self._entries.pop(key, None)
