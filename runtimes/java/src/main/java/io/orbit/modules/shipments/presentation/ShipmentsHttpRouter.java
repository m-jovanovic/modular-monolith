package io.orbit.modules.shipments.presentation;

import io.orbit.common.application.IRequestAuthenticator;
import io.orbit.common.presentation.OrbitFunctionalRoutes;
import io.orbit.modules.shipments.application.ShipmentsApplicationFacade;
import io.orbit.modules.shipments.application.ShipmentsContracts.DispatchShipmentCommand;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

@Configuration
public class ShipmentsHttpRouter {
    public record DispatchPayload(String carrier, String trackingCode) {
    }

    @Bean
    public RouterFunction<ServerResponse> shipmentsEndpoints(
            ShipmentsApplicationFacade shipments,
            IRequestAuthenticator auth) {
        return RouterFunctions.route()
                .GET("/api/shipments", req ->
                        OrbitFunctionalRoutes.guarded(req, auth, "shipments:read", (r, u) ->
                                OrbitFunctionalRoutes.ok(shipments.getShipments(r.param("status").orElse(null)))))
                .GET("/api/shipments/{id}", req ->
                        OrbitFunctionalRoutes.guarded(req, auth, "shipments:read", (r, u) ->
                                OrbitFunctionalRoutes.ok(shipments.getShipmentById(OrbitFunctionalRoutes.pathUuid(r, "id")))))
                .POST("/api/shipments/{id}/start-picking", req ->
                        OrbitFunctionalRoutes.guarded(req, auth, "shipments:manage", (r, u) ->
                                OrbitFunctionalRoutes.noContent(shipments.startPicking(OrbitFunctionalRoutes.pathUuid(r, "id")))))
                .POST("/api/shipments/{id}/pack", req ->
                        OrbitFunctionalRoutes.guarded(req, auth, "shipments:manage", (r, u) ->
                                OrbitFunctionalRoutes.noContent(shipments.markPacked(OrbitFunctionalRoutes.pathUuid(r, "id")))))
                .POST("/api/shipments/{id}/dispatch", req ->
                        OrbitFunctionalRoutes.guarded(req, auth, "shipments:manage", (r, u) -> {
                            UUID id = OrbitFunctionalRoutes.pathUuid(r, "id");
                            DispatchPayload body = readRequiredBody(r, DispatchPayload.class);
                            return OrbitFunctionalRoutes.noContent(shipments.dispatch(
                                    new DispatchShipmentCommand(id, body.carrier(), body.trackingCode())));
                        }))
                .POST("/api/shipments/{id}/deliver", req ->
                        OrbitFunctionalRoutes.guarded(req, auth, "shipments:manage", (r, u) ->
                                OrbitFunctionalRoutes.noContent(shipments.confirmDelivery(OrbitFunctionalRoutes.pathUuid(r, "id")))))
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
