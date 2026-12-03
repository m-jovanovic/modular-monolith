package io.orbit.modules.orders.presentation;

import io.orbit.common.application.IRequestAuthenticator;
import io.orbit.common.presentation.ApiResults;
import io.orbit.common.presentation.OrbitFunctionalRoutes;
import io.orbit.modules.orders.application.OrdersApplicationFacade;
import io.orbit.modules.orders.application.OrdersContracts.CancelOrderCommand;
import io.orbit.modules.orders.application.OrdersContracts.GetOrdersQuery;
import io.orbit.modules.orders.application.OrdersContracts.PlaceOrderCommand;
import io.orbit.modules.orders.application.OrdersContracts.PlaceOrderLineRequest;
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
public class OrdersHttpRouter {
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

    public record CancelPayload(String reason) {
    }

    @Bean
    public RouterFunction<ServerResponse> ordersEndpoints(
            OrdersApplicationFacade orders,
            IRequestAuthenticator auth) {
        return RouterFunctions.route()
                .GET("/api/orders/overview", req ->
                        OrbitFunctionalRoutes.guarded(req, auth, "orders:read", (r, u) ->
                                OrbitFunctionalRoutes.ok(orders.getOverview())))
                .GET("/api/orders", req ->
                        OrbitFunctionalRoutes.guarded(req, auth, "orders:read", (r, u) -> {
                            boolean mineOnly = r.param("mineOnly").map(Boolean::parseBoolean).orElse(false);
                            boolean canManage = u.permissions().contains("orders:manage");
                            UUID filterCustomer = (mineOnly || !canManage) ? u.userId() : null;
                            String status = r.param("status").orElse(null);
                            int page = r.param("page").map(OrdersHttpRouter::parseIntOrOne).orElse(1);
                            int pageSize = r.param("pageSize").map(s -> parseIntOrDefault(s, 25)).orElse(25);
                            return OrbitFunctionalRoutes.ok(orders.getOrders(
                                    new GetOrdersQuery(filterCustomer, status, page, pageSize)));
                        }))
                .GET("/api/orders/{id}", req ->
                        OrbitFunctionalRoutes.guarded(req, auth, "orders:read", (r, u) ->
                                OrbitFunctionalRoutes.ok(orders.getOrderById(OrbitFunctionalRoutes.pathUuid(r, "id")))))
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
                .POST("/api/orders/{id}/cancel", req ->
                        OrbitFunctionalRoutes.guarded(req, auth, "orders:create", (r, u) -> {
                            UUID id = OrbitFunctionalRoutes.pathUuid(r, "id");
                            CancelPayload payload = readOptionalBody(r, CancelPayload.class);
                            String reason = (payload != null && payload.reason() != null)
                                    ? payload.reason()
                                    : "Cancelled via API";
                            return OrbitFunctionalRoutes.noContent(orders.cancelOrder(new CancelOrderCommand(id, reason)));
                        }))
                .build();
    }

    private static int parseIntOrOne(String val) {
        return parseIntOrDefault(val, 1);
    }

    private static int parseIntOrDefault(String val, int fallback) {
        try {
            return Integer.parseInt(val.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static <T> T readRequiredBody(ServerRequest req, Class<T> type) {
        try {
            return req.body(type);
        } catch (Exception ex) {
            throw new IllegalArgumentException("Malformed JSON body.", ex);
        }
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
