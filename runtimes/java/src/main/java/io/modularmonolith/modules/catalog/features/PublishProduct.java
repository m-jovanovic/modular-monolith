package io.modularmonolith.modules.catalog.features;

import io.modularmonolith.common.application.ICommand;
import io.modularmonolith.common.application.IDateTimeProvider;
import io.modularmonolith.common.application.IDomainEventHandler;
import io.modularmonolith.common.application.IEventBus;
import io.modularmonolith.common.application.ValidationSupport;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.domain.ValidationDomainError;
import io.modularmonolith.common.presentation.ApiResults;
import io.modularmonolith.common.presentation.RequirePermission;
import io.modularmonolith.modules.catalog.contracts.ProductPublishedIntegrationEvent;
import io.modularmonolith.modules.catalog.database.CatalogDb;
import io.modularmonolith.modules.catalog.database.ProductRepository;
import io.modularmonolith.modules.catalog.domain.products.Product;
import io.modularmonolith.modules.catalog.domain.products.ProductErrors;
import io.modularmonolith.modules.catalog.domain.products.ProductPublishedDomainEvent;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** The PublishProduct use case: its request types, handler, endpoint and event handlers. */
public final class PublishProduct {
    private PublishProduct() {
    }

    public static final class ProductPublishedDomainEventHandler implements IDomainEventHandler<ProductPublishedDomainEvent> {
        private final IEventBus eventBus;

        public ProductPublishedDomainEventHandler(IEventBus eventBus) {
            this.eventBus = eventBus;
        }

        @Override
        public Class<ProductPublishedDomainEvent> eventType() {
            return ProductPublishedDomainEvent.class;
        }

        @Override
        public void handle(ProductPublishedDomainEvent ev) {
            eventBus.publish(new ProductPublishedIntegrationEvent(
                    ev.id(),
                    ev.occurredOnUtc(),
                    ev.productId(),
                    ev.sku(),
                    ev.name(),
                    ev.unitPrice(),
                    ev.currency(),
                    ev.initialStockQuantity(),
                    ev.reorderThreshold()));
        }
    }

    public static record PublishProductCommand(UUID productId) implements ICommand<Void> {
    }

    public static final class PublishProductCommandHandler {
        private final ProductRepository productRepo;
        private final IDateTimeProvider clock;
        private final CatalogDb uow;

        public PublishProductCommandHandler(
                ProductRepository productRepo,
                IDateTimeProvider clock,
                CatalogDb uow) {
            this.productRepo = productRepo;
            this.clock = clock;
            this.uow = uow;
        }
        public Result<Void> handle(PublishProductCommand cmd) {
            Optional<ValidationDomainError> err = ValidationSupport.create()
                    .notEmptyUuid("ProductId", cmd.productId())
                    .build();
            if (err.isPresent()) {
                return Result.failure(err.get());
            }

            return uow.inTransaction(() -> {
                Optional<Product> opt = productRepo.getProductById(cmd.productId());
                if (opt.isEmpty()) {
                    return Result.failure(ProductErrors.notFound(cmd.productId()));
                }
                Product p = opt.get();
                Result<Void> res = p.publish(clock.utcNow());
                if (res.isFailure()) {
                    return res;
                }
                productRepo.update(p);
                return Result.success();
            });
        }
    }

    @RestController
    public static final class PublishProductEndpoint {
        private final PublishProductCommandHandler publishProductHandler;

        public PublishProductEndpoint(PublishProductCommandHandler publishProductHandler) {
            this.publishProductHandler = publishProductHandler;
        }

        @PostMapping("/api/catalog/products/{id}/publish")
        @RequirePermission("catalog:modify")
        public ResponseEntity<Object> activateSku(@PathVariable("id") UUID id) {
            return ApiResults.noContent(publishProductHandler.handle(new PublishProductCommand(id)));
        }
    }
}
