package io.orbit.modules.users.application.users.updateuserprofile;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record UpdateUserProfileCommand(UUID userId, String firstName, String lastName) implements ICommand<Void> {
}
