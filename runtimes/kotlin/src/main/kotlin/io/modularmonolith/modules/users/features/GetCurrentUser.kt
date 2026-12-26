package io.modularmonolith.modules.users.features

import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.ok
import io.modularmonolith.common.web.problem
import io.modularmonolith.modules.users.database.UserQueries
import io.modularmonolith.modules.users.domain.UserErrors

fun ApiRoutes.getCurrentUser(queries: UserQueries) = get("/api/users/me", permission = "users:read") {
    // Permissions are cached for a minute, so the caller can outlive a row that an operator deleted.
    queries.user(user.userId)?.let { ok(it) } ?: problem(UserErrors.notFound(user.userId))
}
