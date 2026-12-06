package io.modularmonolith.modules.inventory.features;

import io.modularmonolith.common.application.ICommand;
import io.modularmonolith.common.application.IDateTimeProvider;
import io.modularmonolith.common.application.IDomainEventHandler;
import io.modularmonolith.common.application.IEventBus;
import io.modularmonolith.common.application.IRequestAuthenticator;
import io.modularmonolith.common.application.ValidationSupport;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.domain.ValidationDomainError;
import io.modularmonolith.common.presentation.AppFunctionalRoutes;
import io.modularmonolith.modules.inventory.contracts.LowStockDetectedIntegrationEvent;
import io.modularmonolith.modules.inventory.database.InventoryDb;
import io.modularmonolith.modules.inventory.database.StockRepository;
import io.modularmonolith.modules.inventory.domain.stock.InventoryErrors;
import io.modularmonolith.modules.inventory.domain.stock.LowStockDetectedDomainEvent;
import io.modularmonolith.modules.inventory.domain.stock.StockItem;
import io.modularmonolith.modules.inventory.domain.stock.StockMovement;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

/** The AdjustStock use case: its request types, handler, endpoint and event handlers. */
public final class AdjustStock {
    private AdjustStock() {
    }

    public static record AdjustStockCommand(
            UUID productId,
            int quantityDelta,
            Integer reorderThreshold,
            String reason) implements ICommand<Void> {
    }

    public static final class AdjustStockCommandHandler {
        private final StockRepository stockRepo;
        private final IDateTimeProvider clock;
        private final InventoryDb uow;

        public AdjustStockCommandHandler(
                StockRepository stockRepo,
                IDateTimeProvider clock,
                InventoryDb uow) {
            this.stockRepo = stockRepo;
            this.clock = clock;
            this.uow = uow;
        }
        public Result<Void> handle(AdjustStockCommand cmd) {
            Optional<ValidationDomainError> err = ValidationSupport.create()
                    .notEmptyUuid("ProductId", cmd.productId())
                    .notBlank("Reason", cmd.reason()).maxLength("Reason", cmd.reason(), 250)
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
                Result<StockMovement> res = item.adjust(cmd.quantityDelta(), cmd.reorderThreshold(), cmd.reason(), clock.utcNow());
                if (res.isFailure()) {
                    return Result.failure(res.error());
                }
                stockRepo.updateStockItem(item);
                stockRepo.insertMovement(res.value());
                return Result.success();
            });
        }
    }

    public static final class LowStockDetectedDomainEventHandler implements IDomainEventHandler<LowStockDetectedDomainEvent> {
        private final IEventBus eventBus;

        public LowStockDetectedDomainEventHandler(IEventBus eventBus) {
            this.eventBus = eventBus;
        }

        @Override
        public Class<LowStockDetectedDomainEvent> eventType() {
            return LowStockDetectedDomainEvent.class;
        }

        @Override
        public void handle(LowStockDetectedDomainEvent ev) {
            eventBus.publish(new LowStockDetectedIntegrationEvent(
                    ev.id(), ev.occurredOnUtc(), ev.productId(), ev.sku(), ev.productName(),
                    ev.availableQuantity(), ev.reorderThreshold()));
        }
    }

    @Configuration
    public static class AdjustStockEndpoint {
        public record AdjustPayload(int quantityDelta, Integer reorderThreshold, String reason) {
        }

        @Bean
        public RouterFunction<ServerResponse> adjustStockRoute(
                AdjustStockCommandHandler adjustHandler,
                IRequestAuthenticator auth) {
            return RouterFunctions.route()
                    .PUT("/api/inventory/stock/{productId}/adjust", req ->
                            AppFunctionalRoutes.guarded(req, auth, "inventory:modify", (r, u) -> {
                                UUID productId = AppFunctionalRoutes.pathUuid(r, "productId");
                                AdjustPayload body = readBody(r, AdjustPayload.class);
                                return AppFunctionalRoutes.noContent(adjustHandler.handle(new AdjustStockCommand(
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
}
