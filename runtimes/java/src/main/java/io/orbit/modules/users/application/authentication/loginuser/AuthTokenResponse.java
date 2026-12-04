package io.orbit.modules.users.application.authentication.loginuser;

import java.util.List;
import java.util.UUID;

public record AuthTokenResponse(
        String accessToken,
        UUID userId,
        String email,
        String firstName,
        String lastName,
        List<String> roles,
        List<String> permissions) {
}
