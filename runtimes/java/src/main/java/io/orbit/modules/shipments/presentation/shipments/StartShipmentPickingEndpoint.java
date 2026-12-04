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
public class StartShipmentPickingEndpoint {

    @Bean
    public RouterFunction<ServerResponse> startShipmentPickingRoute(
            ShipmentsApplicationFacade shipments,
            IRequestAuthenticator auth) {
        return RouterFunctions.route()
                .POST("/api/shipments/{id}/start-picking", req ->
                        OrbitFunctionalRoutes.guarded(req, auth, "shipments:manage", (r, u) ->
                                OrbitFunctionalRoutes.noContent(shipments.startPicking(OrbitFunctionalRoutes.pathUuid(r, "id")))))
                .build();
    }
}
