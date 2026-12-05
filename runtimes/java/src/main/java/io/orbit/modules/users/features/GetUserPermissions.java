package io.orbit.modules.users.features;

import io.orbit.common.application.IPermissionService;
import io.orbit.common.application.IQuery;
import io.orbit.common.domain.DomainError;
import io.orbit.common.domain.Result;
import io.orbit.modules.users.database.UserRepository;

/** The GetUserPermissions use case: its request types, handler, endpoint and event handlers. */
public final class GetUserPermissions {
    private GetUserPermissions() {
    }

    public static record GetUserPermissionsQuery(String identityId)
            implements IQuery<IPermissionService.PermissionsResponse> {
    }

    public static final class GetUserPermissionsQueryHandler {
        private final UserRepository readQueries;

        public GetUserPermissionsQueryHandler(UserRepository readQueries) {
            this.readQueries = readQueries;
        }
        public Result<IPermissionService.PermissionsResponse> handle(GetUserPermissionsQuery query) {
            return readQueries.findActivePermissions(query.identityId())
                    .map(Result::success)
                    .orElseGet(() -> Result.failure(DomainError.notFound(
                            "Users.PermissionsNotFound",
                            "No active permissions found for identity '" + query.identityId() + "'.")));
        }
    }
}
