package io.orbit.modules.users.application.users.getusers;

import io.orbit.common.application.IQueryHandler;
import io.orbit.common.domain.Result;
import io.orbit.modules.users.application.abstractions.IUsersReadQueries;
import io.orbit.modules.users.application.users.getuser.UserResponse;
import java.util.List;

public final class GetUsersQueryHandler implements IQueryHandler<GetUsersQuery, List<UserResponse>> {
    private final IUsersReadQueries readQueries;

    public GetUsersQueryHandler(IUsersReadQueries readQueries) {
        this.readQueries = readQueries;
    }

    @Override
    public Result<List<UserResponse>> handle(GetUsersQuery query) {
        return Result.success(readQueries.findAllUsers().stream().map(UserResponse::fromRow).toList());
    }
}
