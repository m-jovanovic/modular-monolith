package io.orbit.modules.inventory.features;

import io.orbit.common.application.ICommand;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.IRequestAuthenticator;
import io.orbit.common.application.ValidationSupport;
import io.orbit.common.domain.Result;
import io.orbit.common.domain.ValidationDomainError;
import io.orbit.common.presentation.OrbitFunctionalRoutes;
import io.orbit.modules.inventory.database.InventoryDb;
import io.orbit.modules.inventory.database.StockRepository;
import io.orbit.modules.inventory.domain.stock.InventoryErrors;
import io.orbit.modules.inventory.domain.stock.StockItem;
import io.orbit.modules.inventory.domain.stock.StockMovement;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

/** The RestockItem use case: its request types, handler, endpoint and event handlers. */
public final class RestockItem {
    private RestockItem() {
    }

    public static record RestockItemCommand(UUID productId, int quantity, String reference) implements ICommand<Void> {
    }

    public static final class RestockItemCommandHandler {
        private final StockRepository stockRepo;
        private final IDateTimeProvider clock;
        private final InventoryDb uow;

        public RestockItemCommandHandler(
                StockRepository stockRepo,
                IDateTimeProvider clock,
                InventoryDb uow) {
            this.stockRepo = stockRepo;
            this.clock = clock;
            this.uow = uow;
        }
        public Result<Void> handle(RestockItemCommand cmd) {
            String ref = cmd.reference() != null ? cmd.reference() : "";
            Optional<ValidationDomainError> err = ValidationSupport.create()
                    .notEmptyUuid("ProductId", cmd.productId())
                    .greaterThanZero("Quantity", cmd.quantity())
                    .maxLength("Reference", ref, 250)
                    .build();
            if (err.isPresent()) {
                return Result.failure(err.get());
            }
            return uow.inTransaction(() -> {
                Optional<StockItem> opt = stockRepo.getByProductId(cmd.productId());
                if (opt.isEmpty()) {
                    return Result.failure(InventoryErrors.stockItemNotFound(cmd.productId()));
                }
                StockItem item = opt.get();
                Result<StockMovement> res = item.restock(cmd.quantity(), ref, clock.utcNow());
                if (res.isFailure()) {
                    return Result.failure(res.error());
                }
                stockRepo.updateStockItem(item);
                stockRepo.insertMovement(res.value());
                return Result.success();
            });
        }
    }

    @Configuration
    public static class RestockItemEndpoint {
        public record RestockPayload(int quantity, String reference) {
        }

        @Bean
        public RouterFunction<ServerResponse> restockItemRoute(
                RestockItemCommandHandler restockHandler,
                IRequestAuthenticator auth) {
            return RouterFunctions.route()
                    .POST("/api/inventory/stock/{productId}/restock", req ->
                            OrbitFunctionalRoutes.guarded(req, auth, "inventory:modify", (r, u) -> {
                                UUID productId = OrbitFunctionalRoutes.pathUuid(r, "productId");
                                RestockPayload body = readBody(r, RestockPayload.class);
                                return OrbitFunctionalRoutes.noContent(restockHandler.handle(new RestockItemCommand(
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
}
