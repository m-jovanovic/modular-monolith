package io.modularmonolith.modules.orders.features

import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.ok
import io.modularmonolith.modules.orders.database.OrdersQueries

fun ApiRoutes.getOrders(queries: OrdersQueries) = get("/api/orders", permission = "orders:read") {
    val mineOnly = queryBoolean("mineOnly") ?: false
    ok(
        queries.orders(
            customerId = if (mineOnly) user.userId else user.orderScope(),
            status = queryText("status"),
            search = queryText("search"),
            paging = paging(),
        ),
    )
}
