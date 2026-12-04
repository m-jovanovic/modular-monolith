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
public class GetShipmentByIdEndpoint {

    @Bean
    public RouterFunction<ServerResponse> getShipmentByIdRoute(
            ShipmentsApplicationFacade shipments,
            IRequestAuthenticator auth) {
        return RouterFunctions.route()
                .GET("/api/shipments/{id}", req ->
                        OrbitFunctionalRoutes.guarded(req, auth, "shipments:read", (r, u) ->
                                OrbitFunctionalRoutes.ok(shipments.getShipmentById(OrbitFunctionalRoutes.pathUuid(r, "id"),
                                        u.permissions().contains("shipments:manage") ? null : u.userId()))))
                .build();
    }
}
