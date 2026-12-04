package io.orbit.modules.catalog.application.products.discontinueproduct;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.ValidationSupport;
import io.orbit.common.domain.Result;
import io.orbit.common.domain.ValidationDomainError;
import io.orbit.modules.catalog.domain.abstractions.ICatalogUnitOfWork;
import io.orbit.modules.catalog.domain.products.IProductRepository;
import io.orbit.modules.catalog.domain.products.Product;
import io.orbit.modules.catalog.domain.products.ProductErrors;
import java.util.Optional;

public final class DiscontinueProductCommandHandler implements ICommandHandler<DiscontinueProductCommand, Void> {
    private final IProductRepository productRepo;
    private final IDateTimeProvider clock;
    private final ICatalogUnitOfWork uow;

    public DiscontinueProductCommandHandler(
            IProductRepository productRepo,
            IDateTimeProvider clock,
            ICatalogUnitOfWork uow) {
        this.productRepo = productRepo;
        this.clock = clock;
        this.uow = uow;
    }

    @Override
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
