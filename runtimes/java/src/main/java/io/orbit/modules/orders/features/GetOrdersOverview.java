package io.orbit.modules.orders.features;

import io.orbit.common.application.IQuery;
import io.orbit.common.application.IRequestAuthenticator;
import io.orbit.common.domain.Result;
import io.orbit.common.presentation.OrbitFunctionalRoutes;
import io.orbit.modules.orders.database.OrdersOverviewRow;
import io.orbit.modules.orders.database.OrdersReadQueries;
import java.math.BigDecimal;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerResponse;

/** The GetOrdersOverview use case: its request types, handler, endpoint and event handlers. */
public final class GetOrdersOverview {
    private GetOrdersOverview() {
    }

    public static record GetOrdersOverviewQuery(UUID customerId) implements IQuery<OrdersOverviewResponse> {
    }

    public static final class GetOrdersOverviewQueryHandler {
        private final OrdersReadQueries readQueries;

        public GetOrdersOverviewQueryHandler(OrdersReadQueries readQueries) {
            this.readQueries = readQueries;
        }
        public Result<OrdersOverviewResponse> handle(GetOrdersOverviewQuery query) {
            return Result.success(OrdersOverviewResponse.fromRow(readQueries.computeOverview(query.customerId())));
        }
    }

    public static record OrdersOverviewResponse(
            int totalOrders,
            int pendingStockCount,
            int confirmedCount,
            int shippedCount,
            int deliveredCount,
            int rejectedOrCancelledCount,
            BigDecimal confirmedRevenue) {

        public static OrdersOverviewResponse fromRow(OrdersOverviewRow row) {
            return new OrdersOverviewResponse(
                    row.totalOrders(),
                    row.pendingStockCount(),
                    row.confirmedCount(),
                    row.shippedCount(),
                    row.deliveredCount(),
                    row.rejectedOrCancelledCount(),
                    row.confirmedRevenue());
        }
    }

    @Configuration
    public static class GetOrdersOverviewEndpoint {

        @Bean
        @Order(1)
        public RouterFunction<ServerResponse> getOrdersOverviewRoute(
                GetOrdersOverviewQueryHandler getOverviewHandler,
                IRequestAuthenticator auth) {
            return RouterFunctions.route()
                    .GET("/api/orders/overview", req ->
                            OrbitFunctionalRoutes.guarded(req, auth, "orders:read", (r, u) ->
                                    OrbitFunctionalRoutes.ok(getOverviewHandler.handle(new GetOrdersOverviewQuery(u.permissions().contains("orders:manage") ? null : u.userId())))))
                    .build();
        }
    }
}
