package io.modularmonolith.modules.users.features;

import io.modularmonolith.common.auth.RequirePermission;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.web.ApiResults;
import io.modularmonolith.modules.users.database.UsersDb;
import io.modularmonolith.modules.users.features.GetUser.UserResponse;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The GetUsers use case: its request types, handler, endpoint and event handlers. */
public final class GetUsers {
    private GetUsers() {
    }

    public static record GetUsersQuery() {
    }

    public static final class GetUsersQueryHandler {
        private final UsersDb readQueries;

        public GetUsersQueryHandler(UsersDb readQueries) {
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
