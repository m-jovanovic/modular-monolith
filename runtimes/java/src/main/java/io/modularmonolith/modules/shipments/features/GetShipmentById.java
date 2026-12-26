package io.modularmonolith.modules.shipments.features;

import io.modularmonolith.common.auth.AppAuthContext;
import io.modularmonolith.common.auth.IPermissionService;
import io.modularmonolith.common.auth.RequirePermission;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.web.ApiResults;
import io.modularmonolith.modules.shipments.database.ShipmentResponse;
import io.modularmonolith.modules.shipments.database.ShipmentsReadQueries;
import io.modularmonolith.modules.shipments.domain.shipments.ShipmentErrors;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

public final class GetShipmentById {
    private GetShipmentById() {
    }

    public static record GetShipmentByIdQuery(UUID shipmentId, UUID customerId) {
    }

    public static final class GetShipmentByIdQueryHandler {
        private final ShipmentsReadQueries readQueries;

        public GetShipmentByIdQueryHandler(ShipmentsReadQueries readQueries) {
            this.readQueries = readQueries;
        }
        public Result<ShipmentResponse> handle(GetShipmentByIdQuery query) {
            return readQueries.findShipmentById(query.shipmentId(), query.customerId())
                    .map(Result::success)
                    .orElseGet(() -> Result.failure(ShipmentErrors.notFound(query.shipmentId())));
        }
    }

    @RestController
    public static final class GetShipmentByIdEndpoint {
        private final GetShipmentByIdQueryHandler getShipmentByIdHandler;

        public GetShipmentByIdEndpoint(GetShipmentByIdQueryHandler getShipmentByIdHandler) {
            this.getShipmentByIdHandler = getShipmentByIdHandler;
        }

        @GetMapping("/api/shipments/{id}")
        @RequirePermission("shipments:read")
        public ResponseEntity<Object> get(HttpServletRequest req, @PathVariable UUID id) {
            IPermissionService.AuthenticatedUser caller = AppAuthContext.currentUser(req);
            return ApiResults.ok(getShipmentByIdHandler.handle(new GetShipmentByIdQuery(
                    id, caller.permissions().contains("shipments:manage") ? null : caller.userId())));
        }
    }
}
