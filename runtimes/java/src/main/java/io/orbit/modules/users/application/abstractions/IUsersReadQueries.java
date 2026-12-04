package io.orbit.modules.users.application.abstractions;

import io.orbit.common.application.IPermissionService;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface IUsersReadQueries {
    boolean isOidcAuthMode();

    Optional<UserRow> findUserById(UUID userId);

    List<UserRow> findAllUsers();

    Optional<IPermissionService.PermissionsResponse> findActivePermissions(String identityId);
}
