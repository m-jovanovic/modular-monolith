package io.orbit.modules.users.presentation;

import io.orbit.common.application.IPermissionService;
import io.orbit.common.presentation.ApiResults;
import io.orbit.common.presentation.OrbitAuthContext;
import io.orbit.common.presentation.RequirePermission;
import io.orbit.modules.users.application.UsersApplicationFacade;
import io.orbit.modules.users.application.UsersContracts.ChangeUserRoleCommand;
import io.orbit.modules.users.application.UsersContracts.UpdateUserProfileCommand;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class UsersProfileEndpoints {
    public record ProfilePayload(String firstName, String lastName) {
    }

    public record RolePayload(String roleName) {
    }

    private final UsersApplicationFacade facade;

    public UsersProfileEndpoints(UsersApplicationFacade facade) {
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

    @GetMapping("/api/users")
    @RequirePermission("users:modify")
    public ResponseEntity<Object> listAll() {
        return ApiResults.ok(facade.getAllUsers());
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

    @PutMapping("/api/users/{id}/role")
    @RequirePermission("users:modify")
    public ResponseEntity<Object> assignRole(@PathVariable("id") UUID id, @RequestBody RolePayload body) {
        return ApiResults.noContent(facade.changeRole(new ChangeUserRoleCommand(id, body.roleName())));
    }
}
