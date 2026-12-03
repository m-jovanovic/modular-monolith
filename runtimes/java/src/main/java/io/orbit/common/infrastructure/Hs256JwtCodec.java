package io.orbit.common.infrastructure;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public final class Hs256JwtCodec {
    public record VerifiedClaims(
            String subject,
            String identityId,
            String email,
            String givenName,
            String familyName,
            String fullName,
            Set<String> roles) {
    }

    private static final long CLOCK_SKEW_SECONDS = 30L;

    private final OrbitEnvironmentConfig config;
    private final byte[] secretBytes;

    public Hs256JwtCodec(OrbitEnvironmentConfig config) {
        this.config = config;
        this.secretBytes = config.jwtSecretKey().getBytes(StandardCharsets.UTF_8);
    }

    public String createToken(UUID userId, String identityId, String email, Collection<String> roles) {
        try {
            Instant now = Instant.now();
            Instant exp = now.plusSeconds(config.jwtExpirationMinutes() * 60L);

            JWTClaimsSet claims = new JWTClaimsSet.Builder()
                    .subject(userId.toString())
                    .claim("nameid", identityId)
                    .claim("email", email)
                    .claim("roles", List.copyOf(roles))
                    .jwtID(UUID.randomUUID().toString())
                    .issuer(config.jwtIssuer())
                    .audience(config.jwtAudience())
                    .issueTime(Date.from(now))
                    .expirationTime(Date.from(exp))
                    .build();

            SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
            jwt.sign(new MACSigner(secretBytes));
            return jwt.serialize();
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to sign HS256 JWT.", ex);
        }
    }

    public Optional<VerifiedClaims> verifyToken(String rawToken) {
        try {
            SignedJWT jwt = SignedJWT.parse(rawToken);
            if (!config.isOidcMode()) {
                if (!JWSAlgorithm.HS256.equals(jwt.getHeader().getAlgorithm())) {
                    return Optional.empty();
                }
                JWSVerifier verifier = new MACVerifier(secretBytes);
                if (!jwt.verify(verifier)) {
                    return Optional.empty();
                }
            }

            JWTClaimsSet claims = jwt.getJWTClaimsSet();
            Instant now = Instant.now();

            Date exp = claims.getExpirationTime();
            if (exp == null || exp.toInstant().plusSeconds(CLOCK_SKEW_SECONDS).isBefore(now)) {
                return Optional.empty();
            }

            if (!config.isOidcMode()) {
                if (!config.jwtIssuer().equals(claims.getIssuer())) {
                    return Optional.empty();
                }
                List<String> aud = claims.getAudience();
                if (aud == null || !aud.contains(config.jwtAudience())) {
                    return Optional.empty();
                }
            } else {
                if (!config.oidcAudience().isBlank()) {
                    List<String> aud = claims.getAudience();
                    if (aud == null || !aud.contains(config.oidcAudience())) {
                        return Optional.empty();
                    }
                }
            }

            String sub = claims.getSubject();
            String identityId = firstNonBlank(
                    stringClaim(claims, "nameid"),
                    sub,
                    stringClaim(claims, "oid"));
            if (identityId == null || identityId.isBlank()) {
                return Optional.empty();
            }

            String email = firstNonBlank(
                    stringClaim(claims, "email"),
                    stringClaim(claims, "preferred_username"),
                    stringClaim(claims, "upn"),
                    identityId + "@external.idp.local");

            Set<String> roles = new LinkedHashSet<>();
            Object rolesClaim = claims.getClaim("roles");
            if (rolesClaim instanceof Collection<?> col) {
                for (Object item : col) {
                    if (item != null) {
                        roles.add(item.toString());
                    }
                }
            }
            String singleRole = stringClaim(claims, "http://schemas.microsoft.com/ws/2008/06/identity/claims/role");
            if (singleRole != null && !singleRole.isBlank()) {
                roles.add(singleRole);
            }

            return Optional.of(new VerifiedClaims(
                    sub != null ? sub : identityId,
                    identityId,
                    email,
                    stringClaim(claims, "given_name"),
                    stringClaim(claims, "family_name"),
                    stringClaim(claims, "name"),
                    Set.copyOf(roles)));
        } catch (Exception ex) {
            return Optional.empty();
        }
    }

    private static String stringClaim(JWTClaimsSet claims, String name) {
        Object val = claims.getClaim(name);
        return val != null ? val.toString() : null;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }
}
