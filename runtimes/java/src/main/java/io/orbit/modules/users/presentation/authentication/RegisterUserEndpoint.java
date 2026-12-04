package io.orbit.modules.users.presentation.authentication;

import io.orbit.common.domain.Result;
import io.orbit.common.presentation.ApiResults;
import io.orbit.modules.users.application.UsersApplicationFacade;
import io.orbit.modules.users.application.authentication.registeruser.RegisterUserCommand;
import io.orbit.modules.users.domain.users.UserErrors;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class RegisterUserEndpoint {
    public record RegisterPayload(String email, String password, String firstName, String lastName) {
    }

    private final UsersApplicationFacade facade;

    public RegisterUserEndpoint(UsersApplicationFacade facade) {
        this.facade = facade;
    }

    @PostMapping("/api/users/register")
    public ResponseEntity<Object> register(@RequestBody RegisterPayload body) {
        if (facade.isOidcAuthMode()) {
            return ApiResults.problem(UserErrors.LOCAL_AUTH_DISABLED_REGISTER);
        }
        Result<UUID> res = facade.register(new RegisterUserCommand(
                body.email(), body.password(), body.firstName(), body.lastName(), null));
        return res.match(
                id -> ApiResults.created("/api/users/" + id, Map.of("userId", id)),
                ApiResults::problem);
    }
}
