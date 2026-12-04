package io.orbit.modules.users.application.users.getuser;

import io.orbit.modules.users.application.abstractions.UserRow;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record UserResponse(
        UUID id,
        String email,
        String firstName,
        String lastName,
        boolean isActive,
        Instant createdAtUtc,
        List<String> roles) {

    public static UserResponse fromRow(UserRow row) {
        return new UserResponse(
                row.id(), row.email(), row.firstName(), row.lastName(), row.isActive(), row.createdAtUtc(), row.roles());
    }
}
