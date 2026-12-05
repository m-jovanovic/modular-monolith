package io.modularmonolith.modules.catalog.features;

import io.modularmonolith.common.application.ICommand;
import io.modularmonolith.common.application.IDateTimeProvider;
import io.modularmonolith.common.application.ValidationSupport;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.domain.ValidationDomainError;
import io.modularmonolith.common.presentation.ApiResults;
import io.modularmonolith.common.presentation.RequirePermission;
import io.modularmonolith.modules.catalog.database.CatalogDb;
import io.modularmonolith.modules.catalog.database.CategoryRepository;
import io.modularmonolith.modules.catalog.domain.categories.Category;
import io.modularmonolith.modules.catalog.domain.categories.CategoryErrors;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** The CreateCategory use case: its request types, handler, endpoint and event handlers. */
public final class CreateCategory {
    private CreateCategory() {
    }

    public static record CreateCategoryCommand(String slug, String name, String description) implements ICommand<UUID> {
    }

    public static final class CreateCategoryCommandHandler {
        private static final Pattern CODE_PATTERN = Pattern.compile("^[a-zA-Z0-9-]+$");

        private final CategoryRepository categoryRepo;
        private final IDateTimeProvider clock;
        private final CatalogDb uow;

        public CreateCategoryCommandHandler(
                CategoryRepository categoryRepo,
                IDateTimeProvider clock,
                CatalogDb uow) {
            this.categoryRepo = categoryRepo;
            this.clock = clock;
            this.uow = uow;
        }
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

    @RestController
    public static final class CreateCategoryEndpoint {
        public record NewCategoryBody(String slug, String name, String description) {
        }

        private final CreateCategoryCommandHandler createCategoryHandler;

        public CreateCategoryEndpoint(CreateCategoryCommandHandler createCategoryHandler) {
            this.createCategoryHandler = createCategoryHandler;
        }

        @PostMapping("/api/catalog/categories")
        @RequirePermission("catalog:modify")
        public ResponseEntity<Object> registerCategory(@RequestBody NewCategoryBody body) {
            return createCategoryHandler.handle(new CreateCategoryCommand(body.slug(), body.name(), body.description()))
                    .match(id -> ApiResults.created("/api/catalog/categories/" + id, Map.of("categoryId", id)), ApiResults::problem);
        }
    }
}
