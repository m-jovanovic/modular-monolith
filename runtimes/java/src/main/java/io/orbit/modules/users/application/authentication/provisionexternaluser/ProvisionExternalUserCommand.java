package io.orbit.modules.users.application.authentication.provisionexternaluser;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record ProvisionExternalUserCommand(
        String identityId,
        String email,
        String firstName,
        String lastName) implements ICommand<UUID> {
}
