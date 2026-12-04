package io.orbit.modules.users.application.authentication.registeruser;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record RegisterUserCommand(
        String email,
        String password,
        String firstName,
        String lastName,
        String roleName) implements ICommand<UUID> {
}
