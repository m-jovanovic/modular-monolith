package io.orbit.modules.users.application.users.getuserpermissions;

import io.orbit.common.application.IPermissionService;
import io.orbit.common.application.IQuery;

public record GetUserPermissionsQuery(String identityId)
        implements IQuery<IPermissionService.PermissionsResponse> {
}
