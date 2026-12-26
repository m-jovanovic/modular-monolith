package io.modularmonolith.modules.inventory.features;

import io.modularmonolith.common.Clock;
import io.modularmonolith.common.ValidationSupport;
import io.modularmonolith.common.auth.RequirePermission;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.domain.ValidationDomainError;
import io.modularmonolith.common.eventbus.IEventBus;
import io.modularmonolith.common.outbox.IDomainEventHandler;
import io.modularmonolith.common.web.ApiResults;
import io.modularmonolith.modules.inventory.contracts.LowStockDetectedIntegrationEvent;
import io.modularmonolith.modules.inventory.database.InventoryDb;
import io.modularmonolith.modules.inventory.domain.stock.LowStockDetectedDomainEvent;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

public final class AdjustStock {
    private AdjustStock() {
    }

    public static record AdjustStockCommand(
            UUID productId,
            int quantityDelta,
            Integer reorderThreshold,
            String reason) {
    }

    public static final class AdjustStockCommandHandler {
        private final Clock clock;
        private final InventoryDb uow;

        public AdjustStockCommandHandler(Clock clock, InventoryDb uow) {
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
            return uow.changeStock(cmd.productId(), item -> item.adjust(
                    cmd.quantityDelta(), cmd.reorderThreshold(), cmd.reason(), clock.utcNow()));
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

    @RestController
    public static final class AdjustStockEndpoint {
        public record AdjustPayload(int quantityDelta, Integer reorderThreshold, String reason) {
        }

        private final AdjustStockCommandHandler adjustHandler;

        public AdjustStockEndpoint(AdjustStockCommandHandler adjustHandler) {
            this.adjustHandler = adjustHandler;
        }

        @PutMapping("/api/inventory/stock/{productId}/adjust")
        @RequirePermission("inventory:modify")
        public ResponseEntity<Object> adjust(@PathVariable UUID productId, @RequestBody AdjustPayload body) {
            return ApiResults.noContent(adjustHandler.handle(new AdjustStockCommand(
                    productId, body.quantityDelta(), body.reorderThreshold(), body.reason())));
        }
    }
}
