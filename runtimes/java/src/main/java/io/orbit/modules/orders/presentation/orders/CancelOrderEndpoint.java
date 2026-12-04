package io.orbit.modules.orders.presentation.orders;

import io.orbit.common.application.IRequestAuthenticator;
import io.orbit.common.presentation.OrbitFunctionalRoutes;
import io.orbit.modules.orders.application.OrdersApplicationFacade;
import io.orbit.modules.orders.application.orders.cancelorder.CancelOrderCommand;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

@Configuration
public class CancelOrderEndpoint {
    public record CancelPayload(String reason) {
    }

    @Bean
    public RouterFunction<ServerResponse> cancelOrderRoute(
            OrdersApplicationFacade orders,
            IRequestAuthenticator auth) {
        return RouterFunctions.route()
                .POST("/api/orders/{id}/cancel", req ->
                        OrbitFunctionalRoutes.guarded(req, auth, "orders:create", (r, u) -> {
                            UUID id = OrbitFunctionalRoutes.pathUuid(r, "id");
                            CancelPayload payload = readOptionalBody(r, CancelPayload.class);
                            String reason = (payload != null && payload.reason() != null)
                                    ? payload.reason()
                                    : "Cancelled via API";
                            return OrbitFunctionalRoutes.noContent(orders.cancelOrder(new CancelOrderCommand(id, reason,
                                    u.permissions().contains("orders:manage") ? null : u.userId())));
                        }))
                .build();
    }

    private static <T> T readOptionalBody(ServerRequest req, Class<T> type) {
        try {
            long len = req.headers().contentLength().orElse(-1L);
            if (len == 0L) {
                return null;
            }
            return req.body(type);
        } catch (Exception ex) {
            return null;
        }
    }
}
