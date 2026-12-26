package io.modularmonolith.modules.inventory.features;

import io.modularmonolith.common.Clock;
import io.modularmonolith.common.ValidationSupport;
import io.modularmonolith.common.auth.RequirePermission;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.domain.ValidationDomainError;
import io.modularmonolith.common.web.ApiResults;
import io.modularmonolith.modules.inventory.database.InventoryDb;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

public final class RestockItem {
    private RestockItem() {
    }

    public static record RestockItemCommand(UUID productId, int quantity, String reference) {
    }

    public static final class RestockItemCommandHandler {
        private final Clock clock;
        private final InventoryDb uow;

        public RestockItemCommandHandler(Clock clock, InventoryDb uow) {
            this.clock = clock;
            this.uow = uow;
        }
        public Result<Void> handle(RestockItemCommand cmd) {
            Optional<ValidationDomainError> err = ValidationSupport.create()
                    .notEmptyUuid("ProductId", cmd.productId())
                    .greaterThanZero("Quantity", cmd.quantity())
                    .maxLength("Reference", cmd.reference(), 250)
                    .build();
            if (err.isPresent()) {
                return Result.failure(err.get());
            }
            return uow.changeStock(cmd.productId(),
                    item -> item.restock(cmd.quantity(), cmd.reference(), clock.utcNow()));
        }
    }

    @RestController
    public static final class RestockItemEndpoint {
        public record RestockPayload(int quantity, String reference) {
        }

        private final RestockItemCommandHandler restockHandler;

        public RestockItemEndpoint(RestockItemCommandHandler restockHandler) {
            this.restockHandler = restockHandler;
        }

        @PostMapping("/api/inventory/stock/{productId}/restock")
        @RequirePermission("inventory:modify")
        public ResponseEntity<Object> restock(@PathVariable UUID productId, @RequestBody RestockPayload body) {
            return ApiResults.noContent(restockHandler.handle(new RestockItemCommand(
                    productId, body.quantity(), body.reference())));
        }
    }
}
