package io.modularmonolith.common.infrastructure;

public record RegisteredModuleSchema(
        String moduleName,
        String schemaName,
        String dbContext) {
}
