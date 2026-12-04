package io.orbit.modules.orders.presentation.orders;

import io.orbit.common.application.IRequestAuthenticator;
import io.orbit.common.presentation.OrbitFunctionalRoutes;
import io.orbit.modules.orders.application.OrdersApplicationFacade;
import io.orbit.modules.orders.application.orders.getorders.GetOrdersQuery;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerResponse;

@Configuration
public class GetOrdersEndpoint {

    @Bean
    @Order(2)
    public RouterFunction<ServerResponse> getOrdersRoute(
            OrdersApplicationFacade orders,
            IRequestAuthenticator auth) {
        return RouterFunctions.route()
                .GET("/api/orders", req ->
                        OrbitFunctionalRoutes.guarded(req, auth, "orders:read", (r, u) -> {
                            boolean mineOnly = r.param("mineOnly").map(Boolean::parseBoolean).orElse(false);
                            boolean canManage = u.permissions().contains("orders:manage");
                            UUID filterCustomer = (mineOnly || !canManage) ? u.userId() : null;
                            String status = r.param("status").orElse(null);
                            int page = r.param("page").map(s -> parseIntOrDefault(s, 1)).orElse(1);
                            int pageSize = r.param("pageSize").map(s -> parseIntOrDefault(s, 25)).orElse(25);
                            return OrbitFunctionalRoutes.ok(orders.getOrders(
                                    new GetOrdersQuery(filterCustomer, status, page, pageSize)));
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
