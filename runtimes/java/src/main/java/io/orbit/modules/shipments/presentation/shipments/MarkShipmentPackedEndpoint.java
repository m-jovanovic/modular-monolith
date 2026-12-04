package io.orbit.modules.shipments.presentation.shipments;

import io.orbit.common.application.IRequestAuthenticator;
import io.orbit.common.presentation.OrbitFunctionalRoutes;
import io.orbit.modules.shipments.application.ShipmentsApplicationFacade;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerResponse;

@Configuration
public class MarkShipmentPackedEndpoint {

    @Bean
    public RouterFunction<ServerResponse> markShipmentPackedRoute(
            ShipmentsApplicationFacade shipments,
            IRequestAuthenticator auth) {
        return RouterFunctions.route()
                .POST("/api/shipments/{id}/pack", req ->
                        OrbitFunctionalRoutes.guarded(req, auth, "shipments:manage", (r, u) ->
                                OrbitFunctionalRoutes.noContent(shipments.markPacked(OrbitFunctionalRoutes.pathUuid(r, "id")))))
                .build();
    }
}
