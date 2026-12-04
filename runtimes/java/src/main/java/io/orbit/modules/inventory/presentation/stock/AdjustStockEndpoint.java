package io.orbit.modules.inventory.presentation.stock;

import io.orbit.common.application.IRequestAuthenticator;
import io.orbit.common.presentation.OrbitFunctionalRoutes;
import io.orbit.modules.inventory.application.InventoryApplicationFacade;
import io.orbit.modules.inventory.application.stock.adjuststock.AdjustStockCommand;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

@Configuration
public class AdjustStockEndpoint {
    public record AdjustPayload(int quantityDelta, Integer reorderThreshold, String reason) {
    }

    @Bean
    public RouterFunction<ServerResponse> adjustStockRoute(
            InventoryApplicationFacade inventory,
            IRequestAuthenticator auth) {
        return RouterFunctions.route()
                .PUT("/api/inventory/stock/{productId}/adjust", req ->
                        OrbitFunctionalRoutes.guarded(req, auth, "inventory:modify", (r, u) -> {
                            UUID productId = OrbitFunctionalRoutes.pathUuid(r, "productId");
                            AdjustPayload body = readBody(r, AdjustPayload.class);
                            return OrbitFunctionalRoutes.noContent(inventory.adjust(new AdjustStockCommand(
                                    productId, body.quantityDelta(), body.reorderThreshold(), body.reason())));
                        }))
                .build();
    }

    private static <T> T readBody(ServerRequest req, Class<T> type) {
        try {
            return req.body(type);
        } catch (Exception ex) {
            throw new IllegalArgumentException("Malformed JSON body.", ex);
        }
    }
}
