package io.orbit.modules.users.features;

import io.orbit.common.application.IPermissionService;
import io.orbit.common.application.IQuery;
import io.orbit.common.domain.Result;
import io.orbit.common.presentation.ApiResults;
import io.orbit.common.presentation.OrbitAuthContext;
import io.orbit.common.presentation.RequirePermission;
import io.orbit.modules.users.database.UserRepository;
import io.orbit.modules.users.database.UserRow;
import io.orbit.modules.users.domain.users.UserErrors;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The GetUser use case: its request types, handler, endpoint and event handlers. */
public final class GetUser {
    private GetUser() {
    }

    public static record GetUserQuery(UUID userId) implements IQuery<UserResponse> {
    }

    public static final class GetUserQueryHandler {
        private final UserRepository readQueries;

        public GetUserQueryHandler(UserRepository readQueries) {
            this.readQueries = readQueries;
        }
        public Result<UserResponse> handle(GetUserQuery query) {
            return readQueries.findUserById(query.userId())
                    .map(row -> Result.success(UserResponse.fromRow(row)))
                    .orElseGet(() -> Result.failure(UserErrors.notFound(query.userId())));
        }
    }

    public static record UserResponse(
            UUID id,
            String email,
            String firstName,
            String lastName,
            boolean isActive,
            Instant createdAtUtc,
            List<String> roles) {

        public static UserResponse fromRow(UserRow row) {
            return new UserResponse(
                    row.id(), row.email(), row.firstName(), row.lastName(), row.isActive(), row.createdAtUtc(), row.roles());
        }
    }

    @RestController
    public static final class GetCurrentUserEndpoint {
        private final GetUserQueryHandler getUserHandler;

        public GetCurrentUserEndpoint(GetUserQueryHandler getUserHandler) {
            this.getUserHandler = getUserHandler;
        }

        @GetMapping("/api/users/me")
        @RequirePermission("users:read")
        public ResponseEntity<Object> currentProfile(HttpServletRequest req) {
            IPermissionService.AuthenticatedUser caller = OrbitAuthContext.currentUser(req);
            if (caller == null) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
            }
            return ApiResults.ok(getUserHandler.handle(new GetUserQuery(caller.userId())));
        }
    }
}
