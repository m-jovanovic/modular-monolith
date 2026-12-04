package io.orbit.modules.users.infrastructure.authentication;

import io.orbit.common.infrastructure.OrbitJwtCodec;
import io.orbit.modules.users.domain.abstractions.IJwtProvider;
import java.util.Collection;
import java.util.UUID;

public final class UsersJwtProviderAdapter implements IJwtProvider {
    private final OrbitJwtCodec jwtCodec;

    public UsersJwtProviderAdapter(OrbitJwtCodec jwtCodec) {
        this.jwtCodec = jwtCodec;
    }

    @Override
    public String createToken(UUID userId, String identityId, String email, Collection<String> roles) {
        return jwtCodec.createToken(userId, identityId, email, roles);
    }
}
