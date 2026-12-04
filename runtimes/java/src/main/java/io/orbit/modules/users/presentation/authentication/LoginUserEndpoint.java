package io.orbit.modules.users.presentation.authentication;

import io.orbit.common.presentation.ApiResults;
import io.orbit.modules.users.application.UsersApplicationFacade;
import io.orbit.modules.users.application.authentication.loginuser.LoginUserCommand;
import io.orbit.modules.users.domain.users.UserErrors;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class LoginUserEndpoint {
    public record LoginPayload(String email, String password) {
    }

    private final UsersApplicationFacade facade;

    public LoginUserEndpoint(UsersApplicationFacade facade) {
        this.facade = facade;
    }

    @PostMapping("/api/users/login")
    public ResponseEntity<Object> login(@RequestBody LoginPayload body) {
        if (facade.isOidcAuthMode()) {
            return ApiResults.problem(UserErrors.LOCAL_AUTH_DISABLED_LOGIN);
        }
        return ApiResults.ok(facade.authenticateLocal(new LoginUserCommand(body.email(), body.password())));
    }
}
