package io.modularmonolith.modules.orders.features

import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.ok
import io.modularmonolith.common.web.problem
import io.modularmonolith.modules.orders.database.OrdersQueries
import io.modularmonolith.modules.orders.domain.OrderErrors

fun ApiRoutes.getOrderById(queries: OrdersQueries) = get("/api/orders/{id}", permission = "orders:read") {
    val id = uuid("id")
    queries.order(id, user.orderScope())?.let { ok(it) } ?: problem(OrderErrors.notFound(id))
}
