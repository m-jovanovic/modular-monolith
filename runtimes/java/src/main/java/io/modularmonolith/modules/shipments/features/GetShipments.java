package io.modularmonolith.modules.shipments.features;

import io.modularmonolith.common.application.IQuery;
import io.modularmonolith.common.application.IRequestAuthenticator;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.presentation.AppFunctionalRoutes;
import io.modularmonolith.modules.shipments.database.ShipmentsReadQueries;
import io.modularmonolith.modules.shipments.features.GetShipmentById.ShipmentResponse;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerResponse;

/** The GetShipments use case: its request types, handler, endpoint and event handlers. */
public final class GetShipments {
    private GetShipments() {
    }

    public static record GetShipmentsQuery(String status, UUID customerId) implements IQuery<List<ShipmentResponse>> {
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

    @Configuration
    public static class GetShipmentsEndpoint {

        @Bean
        public RouterFunction<ServerResponse> getShipmentsRoute(
                GetShipmentsQueryHandler getShipmentsHandler,
                IRequestAuthenticator auth) {
            return RouterFunctions.route()
                    .GET("/api/shipments", req ->
                            AppFunctionalRoutes.guarded(req, auth, "shipments:read", (r, u) ->
                                    AppFunctionalRoutes.ok(getShipmentsHandler.handle(new GetShipmentsQuery(r.param("status").orElse(null), u.permissions().contains("shipments:manage") ? null : u.userId())))))
                    .build();
        }
    }
}
