package io.modularmonolith.modules.orders.features

import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.ok
import io.modularmonolith.modules.orders.database.OrdersQueries

fun ApiRoutes.getOrdersOverview(queries: OrdersQueries) = get("/api/orders/overview", permission = "orders:read") {
    ok(queries.overview(user.orderScope()))
}
