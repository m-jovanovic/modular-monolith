package io.orbit.modules.users.presentation.users;

import io.orbit.common.presentation.ApiResults;
import io.orbit.common.presentation.RequirePermission;
import io.orbit.modules.users.application.UsersApplicationFacade;
import io.orbit.modules.users.application.users.changeuserrole.ChangeUserRoleCommand;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class ChangeUserRoleEndpoint {
    public record RolePayload(String roleName) {
    }

    private final UsersApplicationFacade facade;

    public ChangeUserRoleEndpoint(UsersApplicationFacade facade) {
        this.facade = facade;
    }

    @PutMapping("/api/users/{id}/role")
    @RequirePermission("users:modify")
    public ResponseEntity<Object> assignRole(@PathVariable("id") UUID id, @RequestBody RolePayload body) {
        return ApiResults.noContent(facade.changeRole(new ChangeUserRoleCommand(id, body.roleName())));
    }
}
