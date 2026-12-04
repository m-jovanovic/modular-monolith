package io.orbit.modules.users.presentation.users;

import io.orbit.common.presentation.ApiResults;
import io.orbit.common.presentation.RequirePermission;
import io.orbit.modules.users.application.UsersApplicationFacade;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class GetUsersEndpoint {
    private final UsersApplicationFacade facade;

    public GetUsersEndpoint(UsersApplicationFacade facade) {
        this.facade = facade;
    }

    @GetMapping("/api/users")
    @RequirePermission("users:modify")
    public ResponseEntity<Object> listAll() {
        return ApiResults.ok(facade.getAllUsers());
    }
}
