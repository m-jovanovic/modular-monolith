package io.orbit.modules.users.presentation.users;

import io.orbit.common.application.IPermissionService;
import io.orbit.common.presentation.ApiResults;
import io.orbit.common.presentation.OrbitAuthContext;
import io.orbit.common.presentation.RequirePermission;
import io.orbit.modules.users.application.UsersApplicationFacade;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class GetCurrentUserEndpoint {
    private final UsersApplicationFacade facade;

    public GetCurrentUserEndpoint(UsersApplicationFacade facade) {
        this.facade = facade;
    }

    @GetMapping("/api/users/me")
    @RequirePermission("users:read")
    public ResponseEntity<Object> currentProfile(HttpServletRequest req) {
        IPermissionService.AuthenticatedUser caller = OrbitAuthContext.currentUser(req);
        if (caller == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        return ApiResults.ok(facade.getUserById(caller.userId()));
    }
}
