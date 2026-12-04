package io.orbit.modules.orders.presentation.orders;

import io.orbit.common.application.IRequestAuthenticator;
import io.orbit.common.presentation.OrbitFunctionalRoutes;
import io.orbit.modules.orders.application.OrdersApplicationFacade;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerResponse;

@Configuration
public class GetOrderByIdEndpoint {

    @Bean
    @Order(3)
    public RouterFunction<ServerResponse> getOrderByIdRoute(
            OrdersApplicationFacade orders,
            IRequestAuthenticator auth) {
        return RouterFunctions.route()
                .GET("/api/orders/{id}", req ->
                        OrbitFunctionalRoutes.guarded(req, auth, "orders:read", (r, u) ->
                                OrbitFunctionalRoutes.ok(orders.getOrderById(OrbitFunctionalRoutes.pathUuid(r, "id"),
                                        u.permissions().contains("orders:manage") ? null : u.userId()))))
                .build();
    }
}
