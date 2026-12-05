package io.orbit.modules.users.features;

import io.orbit.common.application.IQuery;
import io.orbit.common.domain.Result;
import io.orbit.common.presentation.ApiResults;
import io.orbit.common.presentation.RequirePermission;
import io.orbit.modules.users.database.UserRepository;
import io.orbit.modules.users.features.GetUser.UserResponse;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The GetUsers use case: its request types, handler, endpoint and event handlers. */
public final class GetUsers {
    private GetUsers() {
    }

    public static record GetUsersQuery() implements IQuery<List<UserResponse>> {
    }

    public static final class GetUsersQueryHandler {
        private final UserRepository readQueries;

        public GetUsersQueryHandler(UserRepository readQueries) {
            this.readQueries = readQueries;
        }
        public Result<List<UserResponse>> handle(GetUsersQuery query) {
            return Result.success(readQueries.findAllUsers().stream().map(UserResponse::fromRow).toList());
        }
    }

    @RestController
    public static final class GetUsersEndpoint {
        private final GetUsersQueryHandler getUsersHandler;

        public GetUsersEndpoint(GetUsersQueryHandler getUsersHandler) {
            this.getUsersHandler = getUsersHandler;
        }

        @GetMapping("/api/users")
        @RequirePermission("users:modify")
        public ResponseEntity<Object> listAll() {
            return ApiResults.ok(getUsersHandler.handle(new GetUsersQuery()));
        }
    }
}
