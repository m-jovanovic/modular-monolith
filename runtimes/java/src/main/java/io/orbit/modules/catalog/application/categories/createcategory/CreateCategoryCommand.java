package io.orbit.modules.catalog.application.categories.createcategory;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record CreateCategoryCommand(String slug, String name, String description) implements ICommand<UUID> {
}
