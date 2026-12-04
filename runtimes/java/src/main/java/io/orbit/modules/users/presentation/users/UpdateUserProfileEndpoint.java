package io.orbit.modules.users.presentation.users;

import io.orbit.common.application.IPermissionService;
import io.orbit.common.presentation.ApiResults;
import io.orbit.common.presentation.OrbitAuthContext;
import io.orbit.common.presentation.RequirePermission;
import io.orbit.modules.users.application.UsersApplicationFacade;
import io.orbit.modules.users.application.users.updateuserprofile.UpdateUserProfileCommand;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class UpdateUserProfileEndpoint {
    public record ProfilePayload(String firstName, String lastName) {
    }

    private final UsersApplicationFacade facade;

    public UpdateUserProfileEndpoint(UsersApplicationFacade facade) {
        this.facade = facade;
    }

    @PutMapping("/api/users/me/profile")
    @RequirePermission("users:read")
    public ResponseEntity<Object> editProfile(HttpServletRequest req, @RequestBody ProfilePayload body) {
        IPermissionService.AuthenticatedUser caller = OrbitAuthContext.currentUser(req);
        if (caller == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        return ApiResults.noContent(facade.updateProfile(
                new UpdateUserProfileCommand(caller.userId(), body.firstName(), body.lastName())));
    }
}
