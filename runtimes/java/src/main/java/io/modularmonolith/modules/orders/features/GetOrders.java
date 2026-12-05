package io.modularmonolith.modules.orders.features;

import io.modularmonolith.common.application.IQuery;
import io.modularmonolith.common.application.IRequestAuthenticator;
import io.modularmonolith.common.application.PagedList;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.presentation.AppFunctionalRoutes;
import io.modularmonolith.modules.orders.database.OrderRow;
import io.modularmonolith.modules.orders.database.OrdersReadQueries;
import io.modularmonolith.modules.orders.features.GetOrderById.OrderResponse;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerResponse;

/** The GetOrders use case: its request types, handler, endpoint and event handlers. */
public final class GetOrders {
    private GetOrders() {
    }

    public static record GetOrdersQuery(
            UUID customerId,
            String status,
            int page,
            int pageSize) implements IQuery<PagedList<OrderResponse>> {
    }

    public static final class GetOrdersQueryHandler {
        private final OrdersReadQueries readQueries;

        public GetOrdersQueryHandler(OrdersReadQueries readQueries) {
            this.readQueries = readQueries;
        }
        public Result<PagedList<OrderResponse>> handle(GetOrdersQuery q) {
            int page = Math.max(1, q.page());
            int pageSize = Math.clamp(q.pageSize(), 1, 100);
            String status = (q.status() == null || q.status().isBlank()) ? null : q.status().trim();
            PagedList<OrderRow> rows = readQueries.findOrders(q.customerId(), status, page, pageSize);
            List<OrderResponse> items = rows.items().stream().map(OrderResponse::fromRow).toList();
            return Result.success(PagedList.of(items, rows.page(), rows.pageSize(), rows.totalCount()));
        }
    }

    @Configuration
    public static class GetOrdersEndpoint {

        @Bean
        @Order(2)
        public RouterFunction<ServerResponse> getOrdersRoute(
                GetOrdersQueryHandler getOrdersHandler,
                IRequestAuthenticator auth) {
            return RouterFunctions.route()
                    .GET("/api/orders", req ->
                            AppFunctionalRoutes.guarded(req, auth, "orders:read", (r, u) -> {
                                boolean mineOnly = r.param("mineOnly").map(Boolean::parseBoolean).orElse(false);
                                boolean canManage = u.permissions().contains("orders:manage");
                                UUID filterCustomer = (mineOnly || !canManage) ? u.userId() : null;
                                String status = r.param("status").orElse(null);
                                int page = r.param("page").map(s -> parseIntOrDefault(s, 1)).orElse(1);
                                int pageSize = r.param("pageSize").map(s -> parseIntOrDefault(s, 25)).orElse(25);
                                return AppFunctionalRoutes.ok(getOrdersHandler.handle(new GetOrdersQuery(filterCustomer, status, page, pageSize)));
                            }))
                    .build();
        }

        private static int parseIntOrDefault(String val, int fallback) {
            try {
                return Integer.parseInt(val.trim());
            } catch (NumberFormatException ex) {
                return fallback;
            }
        }
    }
}
