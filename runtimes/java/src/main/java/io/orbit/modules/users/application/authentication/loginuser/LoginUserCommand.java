package io.orbit.modules.users.application.authentication.loginuser;

import io.orbit.common.application.ICommand;

public record LoginUserCommand(String email, String password) implements ICommand<AuthTokenResponse> {
}
