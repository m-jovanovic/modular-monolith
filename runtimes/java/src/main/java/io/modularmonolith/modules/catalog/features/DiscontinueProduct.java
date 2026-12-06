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
import io.modularmonolith.modules.catalog.contracts.ProductDiscontinuedIntegrationEvent;
import io.modularmonolith.modules.catalog.database.CatalogDb;
import io.modularmonolith.modules.catalog.database.ProductRepository;
import io.modularmonolith.modules.catalog.domain.products.Product;
import io.modularmonolith.modules.catalog.domain.products.ProductDiscontinuedDomainEvent;
import io.modularmonolith.modules.catalog.domain.products.ProductErrors;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** The DiscontinueProduct use case: its request types, handler, endpoint and event handlers. */
public final class DiscontinueProduct {
    private DiscontinueProduct() {
    }

    public static record DiscontinueProductCommand(UUID productId) implements ICommand<Void> {
    }

    public static final class DiscontinueProductCommandHandler {
        private final ProductRepository productRepo;
        private final IDateTimeProvider clock;
        private final CatalogDb uow;

        public DiscontinueProductCommandHandler(
                ProductRepository productRepo,
                IDateTimeProvider clock,
                CatalogDb uow) {
            this.productRepo = productRepo;
            this.clock = clock;
            this.uow = uow;
        }
        public Result<Void> handle(DiscontinueProductCommand cmd) {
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
                Result<Void> res = p.discontinue(clock.utcNow());
                if (res.isFailure()) {
                    return res;
                }
                productRepo.update(p);
                return Result.success();
            });
        }
    }

    public static final class ProductDiscontinuedDomainEventHandler
            implements IDomainEventHandler<ProductDiscontinuedDomainEvent> {
        private final IEventBus eventBus;

        public ProductDiscontinuedDomainEventHandler(IEventBus eventBus) {
            this.eventBus = eventBus;
        }

        @Override
        public Class<ProductDiscontinuedDomainEvent> eventType() {
            return ProductDiscontinuedDomainEvent.class;
        }

        @Override
        public void handle(ProductDiscontinuedDomainEvent ev) {
            eventBus.publish(new ProductDiscontinuedIntegrationEvent(
                    ev.id(),
                    ev.occurredOnUtc(),
                    ev.productId(),
                    ev.sku()));
        }
    }

    @RestController
    public static final class DiscontinueProductEndpoint {
        private final DiscontinueProductCommandHandler discontinueProductHandler;

        public DiscontinueProductEndpoint(DiscontinueProductCommandHandler discontinueProductHandler) {
            this.discontinueProductHandler = discontinueProductHandler;
        }

        @PostMapping("/api/catalog/products/{id}/discontinue")
        @RequirePermission("catalog:modify")
        public ResponseEntity<Object> retireSku(@PathVariable("id") UUID id) {
            return ApiResults.noContent(discontinueProductHandler.handle(new DiscontinueProductCommand(id)));
        }
    }
}
