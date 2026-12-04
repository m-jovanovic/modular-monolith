package io.orbit.modules.catalog.application.products.updateproductdetails;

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

public final class UpdateProductDetailsCommandHandler implements ICommandHandler<UpdateProductDetailsCommand, Void> {
    private final IProductRepository productRepo;
    private final IDateTimeProvider clock;
    private final ICatalogUnitOfWork uow;

    public UpdateProductDetailsCommandHandler(
            IProductRepository productRepo,
            IDateTimeProvider clock,
            ICatalogUnitOfWork uow) {
        this.productRepo = productRepo;
        this.clock = clock;
        this.uow = uow;
    }

    @Override
    public Result<Void> handle(UpdateProductDetailsCommand cmd) {
        String desc = cmd.description() != null ? cmd.description() : "";
        Optional<ValidationDomainError> err = ValidationSupport.create()
                .notEmptyUuid("ProductId", cmd.productId())
                .notBlank("Name", cmd.name()).maxLength("Name", cmd.name(), 200)
                .maxLength("Description", desc, 2000)
                .greaterThanZero("WeightGrams", cmd.weightGrams())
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
            Result<Void> res = p.updateDetails(cmd.name(), desc, cmd.weightGrams(), clock.utcNow());
            if (res.isFailure()) {
                return res;
            }
            productRepo.update(p);
            return Result.success();
        });
    }
}
