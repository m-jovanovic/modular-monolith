package io.orbit.modules.users.application.users.getuser;

import io.orbit.common.application.IQueryHandler;
import io.orbit.common.domain.Result;
import io.orbit.modules.users.application.abstractions.IUsersReadQueries;
import io.orbit.modules.users.domain.users.UserErrors;

public final class GetUserQueryHandler implements IQueryHandler<GetUserQuery, UserResponse> {
    private final IUsersReadQueries readQueries;

    public GetUserQueryHandler(IUsersReadQueries readQueries) {
        this.readQueries = readQueries;
    }

    @Override
    public Result<UserResponse> handle(GetUserQuery query) {
        return readQueries.findUserById(query.userId())
                .map(row -> Result.success(UserResponse.fromRow(row)))
                .orElseGet(() -> Result.failure(UserErrors.notFound(query.userId())));
    }
}
