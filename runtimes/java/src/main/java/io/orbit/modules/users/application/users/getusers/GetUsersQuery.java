package io.orbit.modules.users.application.users.getusers;

import io.orbit.common.application.IQuery;
import io.orbit.modules.users.application.users.getuser.UserResponse;
import java.util.List;

public record GetUsersQuery() implements IQuery<List<UserResponse>> {
}
