package io.orbit.modules.orders.presentation.orders;

import io.orbit.common.application.IRequestAuthenticator;
import io.orbit.common.presentation.ApiResults;
import io.orbit.common.presentation.OrbitFunctionalRoutes;
import io.orbit.modules.orders.application.OrdersApplicationFacade;
import io.orbit.modules.orders.application.orders.placeorder.PlaceOrderCommand;
import io.orbit.modules.orders.application.orders.placeorder.PlaceOrderLineRequest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

@Configuration
public class PlaceOrderEndpoint {
    public record OrderLinePayload(UUID productId, int quantity) {
    }

    public record PlaceOrderPayload(
            String recipientName,
            String shippingStreet,
            String shippingCity,
            String shippingCountry,
            String shippingPostalCode,
            List<OrderLinePayload> items) {
    }

    @Bean
    public RouterFunction<ServerResponse> placeOrderRoute(
            OrdersApplicationFacade orders,
            IRequestAuthenticator auth) {
        return RouterFunctions.route()
                .POST("/api/orders", req ->
                        OrbitFunctionalRoutes.guarded(req, auth, "orders:create", (r, u) -> {
                            PlaceOrderPayload p = readRequiredBody(r, PlaceOrderPayload.class);
                            List<PlaceOrderLineRequest> lines = p.items() == null
                                    ? List.of()
                                    : p.items().stream()
                                            .map(i -> new PlaceOrderLineRequest(i.productId(), i.quantity()))
                                            .toList();
                            return orders.placeOrder(new PlaceOrderCommand(
                                            u.userId(),
                                            u.email(),
                                            p.recipientName(),
                                            p.shippingStreet(),
                                            p.shippingCity(),
                                            p.shippingCountry(),
                                            p.shippingPostalCode(),
                                            lines))
                                    .match(
                                            id -> OrbitFunctionalRoutes.created("/api/orders/" + id, Map.of("orderId", id)),
                                            fail -> OrbitFunctionalRoutes.fromEntity(ApiResults.problem(fail)));
                        }))
                .build();
    }

    private static <T> T readRequiredBody(ServerRequest req, Class<T> type) {
        try {
            return req.body(type);
        } catch (Exception ex) {
            throw new IllegalArgumentException("Malformed JSON body.", ex);
        }
    }
}
