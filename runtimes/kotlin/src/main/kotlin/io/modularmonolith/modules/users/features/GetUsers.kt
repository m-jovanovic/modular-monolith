package io.modularmonolith.modules.users.features

import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.ok
import io.modularmonolith.modules.users.database.UserQueries

fun ApiRoutes.getUsers(queries: UserQueries) = get("/api/users", permission = "users:modify") {
    ok(queries.users(paging(), queryText("search"), queryText("role"), queryText("status")))
}
