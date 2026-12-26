package io.modularmonolith.modules.users.features;

import io.modularmonolith.common.PagedList;
import io.modularmonolith.common.auth.RequirePermission;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.web.ApiResults;
import io.modularmonolith.modules.users.database.UsersDb;
import io.modularmonolith.modules.users.features.GetUser.UserResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The GetUsers use case: its request types, handler, endpoint and event handlers. */
public final class GetUsers {
    private GetUsers() {
    }

    public static record GetUsersQuery(String search, String role, String status, Integer page, Integer pageSize) {
    }

    public static final class GetUsersQueryHandler {
        private final UsersDb readQueries;

        public GetUsersQueryHandler(UsersDb readQueries) {
            this.readQueries = readQueries;
        }
        public Result<PagedList<UserResponse>> handle(GetUsersQuery query) {
            PagedList.Paging paging = PagedList.normalize(query.page(), query.pageSize());
            String search = trimmed(query.search());
            String role = trimmed(query.role());
            String status = trimmed(query.status());
            int total = readQueries.countUsers(search, role, status);
            return Result.success(PagedList.of(
                    readQueries.findUsersPage(search, role, status, paging.pageSize(), paging.offset()).stream()
                            .map(UserResponse::fromRow)
                            .toList(),
                    paging,
                    total));
        }

        private static String trimmed(String value) {
            return (value == null || value.isBlank()) ? null : value.trim();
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
        public ResponseEntity<Object> listAll(
                @RequestParam(required = false) String search,
                @RequestParam(required = false) String role,
                @RequestParam(required = false) String status,
                @RequestParam(required = false) Integer page,
                @RequestParam(required = false) Integer pageSize) {
            return ApiResults.ok(getUsersHandler.handle(new GetUsersQuery(search, role, status, page, pageSize)));
        }
    }
}
