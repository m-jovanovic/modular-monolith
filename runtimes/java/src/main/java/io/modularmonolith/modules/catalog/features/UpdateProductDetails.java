package io.modularmonolith.modules.catalog.features;

import io.modularmonolith.common.Clock;
import io.modularmonolith.common.ValidationSupport;
import io.modularmonolith.common.auth.RequirePermission;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.domain.ValidationDomainError;
import io.modularmonolith.common.web.ApiResults;
import io.modularmonolith.modules.catalog.database.CatalogDb;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

public final class UpdateProductDetails {
    private UpdateProductDetails() {
    }

    public static record UpdateProductDetailsCommand(
            UUID productId,
            String name,
            String description,
            int weightGrams) {
    }

    public static final class UpdateProductDetailsCommandHandler {
        private final Clock clock;
        private final CatalogDb uow;

        public UpdateProductDetailsCommandHandler(Clock clock, CatalogDb uow) {
            this.clock = clock;
            this.uow = uow;
        }
        public Result<Void> handle(UpdateProductDetailsCommand cmd) {
            Optional<ValidationDomainError> err = ValidationSupport.create()
                    .notEmptyUuid("ProductId", cmd.productId())
                    .notBlank("Name", cmd.name()).maxLength("Name", cmd.name(), 200)
                    .maxLength("Description", cmd.description(), 2000)
                    .greaterThanZero("WeightGrams", cmd.weightGrams())
                    .build();
            if (err.isPresent()) {
                return Result.failure(err.get());
            }

            return uow.change(cmd.productId(),
                    p -> p.updateDetails(cmd.name(), cmd.description(), cmd.weightGrams(), clock.utcNow()));
        }
    }

    @RestController
    public static final class UpdateProductDetailsEndpoint {
        public record SkuMetadataBody(String name, String description, int weightGrams) {
        }

        private final UpdateProductDetailsCommandHandler updateDetailsHandler;

        public UpdateProductDetailsEndpoint(UpdateProductDetailsCommandHandler updateDetailsHandler) {
            this.updateDetailsHandler = updateDetailsHandler;
        }

        @PutMapping("/api/catalog/products/{id}")
        @RequirePermission("catalog:modify")
        public ResponseEntity<Object> amendMetadata(@PathVariable("id") UUID id, @RequestBody SkuMetadataBody body) {
            return ApiResults.noContent(updateDetailsHandler.handle(new UpdateProductDetailsCommand(
                    id, body.name(), body.description(), body.weightGrams())));
        }
    }
}
