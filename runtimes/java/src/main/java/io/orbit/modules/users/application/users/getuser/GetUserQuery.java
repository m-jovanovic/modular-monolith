package io.orbit.modules.users.application.users.getuser;

import io.orbit.common.application.IQuery;
import java.util.UUID;

public record GetUserQuery(UUID userId) implements IQuery<UserResponse> {
}
