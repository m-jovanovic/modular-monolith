package io.orbit.modules.inventory.presentation.stock;

import io.orbit.common.application.IRequestAuthenticator;
import io.orbit.common.presentation.OrbitFunctionalRoutes;
import io.orbit.modules.inventory.application.InventoryApplicationFacade;
import io.orbit.modules.inventory.application.stock.restockitem.RestockItemCommand;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

@Configuration
public class RestockItemEndpoint {
    public record RestockPayload(int quantity, String reference) {
    }

    @Bean
    public RouterFunction<ServerResponse> restockItemRoute(
            InventoryApplicationFacade inventory,
            IRequestAuthenticator auth) {
        return RouterFunctions.route()
                .POST("/api/inventory/stock/{productId}/restock", req ->
                        OrbitFunctionalRoutes.guarded(req, auth, "inventory:modify", (r, u) -> {
                            UUID productId = OrbitFunctionalRoutes.pathUuid(r, "productId");
                            RestockPayload body = readBody(r, RestockPayload.class);
                            return OrbitFunctionalRoutes.noContent(inventory.restock(new RestockItemCommand(
                                    productId, body.quantity(), body.reference() != null ? body.reference() : "")));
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
