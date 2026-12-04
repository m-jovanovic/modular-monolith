package io.orbit.modules.catalog.application.categories.createcategory;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.ValidationSupport;
import io.orbit.common.domain.Result;
import io.orbit.common.domain.ValidationDomainError;
import io.orbit.modules.catalog.domain.abstractions.ICatalogUnitOfWork;
import io.orbit.modules.catalog.domain.categories.Category;
import io.orbit.modules.catalog.domain.categories.CategoryErrors;
import io.orbit.modules.catalog.domain.categories.ICategoryRepository;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

public final class CreateCategoryCommandHandler implements ICommandHandler<CreateCategoryCommand, UUID> {
    private static final Pattern CODE_PATTERN = Pattern.compile("^[a-zA-Z0-9-]+$");

    private final ICategoryRepository categoryRepo;
    private final IDateTimeProvider clock;
    private final ICatalogUnitOfWork uow;

    public CreateCategoryCommandHandler(
            ICategoryRepository categoryRepo,
            IDateTimeProvider clock,
            ICatalogUnitOfWork uow) {
        this.categoryRepo = categoryRepo;
        this.clock = clock;
        this.uow = uow;
    }

    @Override
    public Result<UUID> handle(CreateCategoryCommand cmd) {
        String desc = cmd.description() != null ? cmd.description() : "";
        Optional<ValidationDomainError> err = ValidationSupport.create()
                .notBlank("Slug", cmd.slug()).maxLength("Slug", cmd.slug(), 80)
                .matches("Slug", cmd.slug(), CODE_PATTERN, "'Slug' must contain only letters, digits, or hyphens.")
                .notBlank("Name", cmd.name()).maxLength("Name", cmd.name(), 120)
                .maxLength("Description", desc, 500)
                .build();
        if (err.isPresent()) {
            return Result.failure(err.get());
        }

        String normalizedSlug = cmd.slug().trim().toLowerCase(Locale.ROOT);
        return uow.inTransaction(() -> {
            if (categoryRepo.existsBySlug(normalizedSlug)) {
                return Result.failure(CategoryErrors.SLUG_EXISTS);
            }
            Result<Category> created = Category.create(normalizedSlug, cmd.name(), desc, clock.utcNow());
            if (created.isFailure()) {
                return Result.failure(created.error());
            }
            categoryRepo.insert(created.value());
            return Result.success(created.value().id());
        });
    }
}
