package io.modularmonolith.modules.orders.features;

import io.modularmonolith.common.auth.AppAuthContext;
import io.modularmonolith.common.auth.IPermissionService;
import io.modularmonolith.common.auth.RequirePermission;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.web.ApiResults;
import io.modularmonolith.modules.orders.database.OrderResponse;
import io.modularmonolith.modules.orders.database.OrdersReadQueries;
import io.modularmonolith.modules.orders.domain.orders.OrderErrors;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

public final class GetOrderById {
    private GetOrderById() {
    }

    public static record GetOrderByIdQuery(UUID orderId, UUID customerId) {
    }

    public static final class GetOrderByIdQueryHandler {
        private final OrdersReadQueries readQueries;

        public GetOrderByIdQueryHandler(OrdersReadQueries readQueries) {
            this.readQueries = readQueries;
        }
        public Result<OrderResponse> handle(GetOrderByIdQuery query) {
            return readQueries.findOrderById(query.orderId(), query.customerId())
                    .map(Result::success)
                    .orElseGet(() -> Result.failure(OrderErrors.notFound(query.orderId())));
        }
    }

    @RestController
    public static final class GetOrderByIdEndpoint {
        private final GetOrderByIdQueryHandler getOrderByIdHandler;

        public GetOrderByIdEndpoint(GetOrderByIdQueryHandler getOrderByIdHandler) {
            this.getOrderByIdHandler = getOrderByIdHandler;
        }

        @GetMapping("/api/orders/{id}")
        @RequirePermission("orders:read")
        public ResponseEntity<Object> get(HttpServletRequest req, @PathVariable UUID id) {
            IPermissionService.AuthenticatedUser caller = AppAuthContext.currentUser(req);
            return ApiResults.ok(getOrderByIdHandler.handle(new GetOrderByIdQuery(
                    id, caller.permissions().contains("orders:manage") ? null : caller.userId())));
        }
    }
}
