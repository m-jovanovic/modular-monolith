package io.orbit.modules.users.application.users.getuserpermissions;

import io.orbit.common.application.IPermissionService;
import io.orbit.common.application.IQueryHandler;
import io.orbit.common.domain.DomainError;
import io.orbit.common.domain.Result;
import io.orbit.modules.users.application.abstractions.IUsersReadQueries;

public final class GetUserPermissionsQueryHandler
        implements IQueryHandler<GetUserPermissionsQuery, IPermissionService.PermissionsResponse> {
    private final IUsersReadQueries readQueries;

    public GetUserPermissionsQueryHandler(IUsersReadQueries readQueries) {
        this.readQueries = readQueries;
    }

    @Override
    public Result<IPermissionService.PermissionsResponse> handle(GetUserPermissionsQuery query) {
        return readQueries.findActivePermissions(query.identityId())
                .map(Result::success)
                .orElseGet(() -> Result.failure(DomainError.notFound(
                        "Users.PermissionsNotFound",
                        "No active permissions found for identity '" + query.identityId() + "'.")));
    }
}
