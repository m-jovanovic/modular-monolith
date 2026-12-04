package io.orbit.modules.users.application.users.changeuserrole;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record ChangeUserRoleCommand(UUID userId, String roleName) implements ICommand<Void> {
}
