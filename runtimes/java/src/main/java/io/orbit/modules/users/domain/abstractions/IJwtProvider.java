package io.orbit.modules.users.domain.abstractions;

import java.util.Collection;
import java.util.UUID;

public interface IJwtProvider {
    String createToken(UUID userId, String identityId, String email, Collection<String> roles);
}
