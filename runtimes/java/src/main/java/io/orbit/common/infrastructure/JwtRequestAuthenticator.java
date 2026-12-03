package io.orbit.common.infrastructure;

import io.orbit.common.application.ICacheService;
import io.orbit.common.application.IPermissionService;
import io.orbit.common.application.IRequestAuthenticator;
import io.orbit.common.domain.Result;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Supplier;

public final class JwtRequestAuthenticator implements IRequestAuthenticator {
    private static final Duration PERMISSION_CACHE_TTL = Duration.ofMinutes(5);

    private final OrbitEnvironmentConfig config;
    private final Hs256JwtCodec jwtCodec;
    private final ICacheService cacheService;
    private final Supplier<IPermissionService> permissionServiceSupplier;

    public JwtRequestAuthenticator(
            OrbitEnvironmentConfig config,
            Hs256JwtCodec jwtCodec,
            ICacheService cacheService,
            Supplier<IPermissionService> permissionServiceSupplier) {
        this.config = config;
        this.jwtCodec = jwtCodec;
        this.cacheService = cacheService;
        this.permissionServiceSupplier = permissionServiceSupplier;
    }

    @Override
    public AuthResult authenticate(String authorizationHeader) {
        if (authorizationHeader == null || !authorizationHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return AuthResult.unauthorized();
        }
        String rawToken = authorizationHeader.substring(7).trim();
        if (rawToken.isEmpty()) {
            return AuthResult.unauthorized();
        }

        Optional<Hs256JwtCodec.VerifiedClaims> verifiedOpt = jwtCodec.verifyToken(rawToken);
        if (verifiedOpt.isEmpty()) {
            return AuthResult.unauthorized();
        }

        Hs256JwtCodec.VerifiedClaims claims = verifiedOpt.get();
        String cacheKey = "auth:permissions:" + claims.identityId();

        IPermissionService.PermissionsResponse resolved = cacheService
                .get(cacheKey, IPermissionService.PermissionsResponse.class)
                .orElseGet(() -> resolveAndCachePermissions(claims, cacheKey));

        if (resolved == null) {
            return AuthResult.unauthorized();
        }

        return AuthResult.authorized(new IPermissionService.AuthenticatedUser(
                resolved.userId(),
                claims.identityId(),
                claims.email(),
                claims.roles(),
                resolved.permissions()));
    }

    private IPermissionService.PermissionsResponse resolveAndCachePermissions(
            Hs256JwtCodec.VerifiedClaims claims,
            String cacheKey) {
        IPermissionService permissionService = permissionServiceSupplier.get();
        Result<IPermissionService.PermissionsResponse> result =
                permissionService.getUserPermissions(claims.identityId());

        if (result.isFailure() && config.isOidcMode() && config.oidcAutoProvisionUsers()) {
            String firstName = claims.givenName();
            String lastName = claims.familyName();
            if (firstName == null || firstName.isBlank()) {
                if (claims.fullName() != null && !claims.fullName().isBlank()) {
                    String[] parts = claims.fullName().trim().split("\\s+", 2);
                    firstName = parts[0];
                    if (lastName == null || lastName.isBlank()) {
                        lastName = parts.length > 1 ? parts[1] : "User";
                    }
                } else {
                    int at = claims.email().indexOf('@');
                    firstName = at > 0 ? claims.email().substring(0, at) : claims.identityId();
                    if (lastName == null || lastName.isBlank()) {
                        lastName = "User";
                    }
                }
            }
            if (lastName == null || lastName.isBlank()) {
                lastName = "User";
            }

            result = permissionService.getOrProvisionExternalUser(new IPermissionService.ExternalIdentityInfo(
                    claims.identityId(),
                    claims.email().toLowerCase(Locale.ROOT),
                    firstName.trim(),
                    lastName.trim()));
        }

        if (result.isFailure()) {
            return null;
        }

        cacheService.set(cacheKey, result.value(), PERMISSION_CACHE_TTL);
        return result.value();
    }
}
