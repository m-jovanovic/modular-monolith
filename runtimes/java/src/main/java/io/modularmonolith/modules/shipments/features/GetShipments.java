package io.modularmonolith.modules.shipments.features;

import io.modularmonolith.common.auth.AppAuthContext;
import io.modularmonolith.common.auth.IPermissionService;
import io.modularmonolith.common.auth.RequirePermission;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.web.ApiResults;
import io.modularmonolith.modules.shipments.database.ShipmentsReadQueries;
import io.modularmonolith.modules.shipments.features.GetShipmentById.ShipmentResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The GetShipments use case: its request types, handler, endpoint and event handlers. */
public final class GetShipments {
    private GetShipments() {
    }

    public static record GetShipmentsQuery(String status, UUID customerId) {
    }

    public static final class GetShipmentsQueryHandler {
        private final ShipmentsReadQueries readQueries;

        public GetShipmentsQueryHandler(ShipmentsReadQueries readQueries) {
            this.readQueries = readQueries;
        }
        public Result<List<ShipmentResponse>> handle(GetShipmentsQuery query) {
            String clean = (query.status() == null || query.status().isBlank()) ? null : query.status().trim();
            return Result.success(readQueries.findShipments(clean, query.customerId()).stream()
                    .map(ShipmentResponse::fromRow)
                    .toList());
        }
    }

    @RestController
    public static final class GetShipmentsEndpoint {
        private final GetShipmentsQueryHandler getShipmentsHandler;

        public GetShipmentsEndpoint(GetShipmentsQueryHandler getShipmentsHandler) {
            this.getShipmentsHandler = getShipmentsHandler;
        }

        @GetMapping("/api/shipments")
        @RequirePermission("shipments:read")
        public ResponseEntity<Object> list(HttpServletRequest req, @RequestParam(required = false) String status) {
        IPermissionService.AuthenticatedUser caller = AppAuthContext.currentUser(req);
            return ApiResults.ok(getShipmentsHandler.handle(new GetShipmentsQuery(
                    status, caller.permissions().contains("shipments:manage") ? null : caller.userId())));
        }
    }
}
