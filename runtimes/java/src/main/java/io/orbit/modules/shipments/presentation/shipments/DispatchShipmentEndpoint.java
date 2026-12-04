package io.orbit.modules.shipments.presentation.shipments;

import io.orbit.common.application.IRequestAuthenticator;
import io.orbit.common.presentation.OrbitFunctionalRoutes;
import io.orbit.modules.shipments.application.ShipmentsApplicationFacade;
import io.orbit.modules.shipments.application.shipments.dispatchshipment.DispatchShipmentCommand;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

@Configuration
public class DispatchShipmentEndpoint {
    public record DispatchPayload(String carrier, String trackingCode) {
    }

    @Bean
    public RouterFunction<ServerResponse> dispatchShipmentRoute(
            ShipmentsApplicationFacade shipments,
            IRequestAuthenticator auth) {
        return RouterFunctions.route()
                .POST("/api/shipments/{id}/dispatch", req ->
                        OrbitFunctionalRoutes.guarded(req, auth, "shipments:manage", (r, u) -> {
                            UUID id = OrbitFunctionalRoutes.pathUuid(r, "id");
                            DispatchPayload body = readRequiredBody(r, DispatchPayload.class);
                            return OrbitFunctionalRoutes.noContent(shipments.dispatch(
                                    new DispatchShipmentCommand(id, body.carrier(), body.trackingCode())));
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
