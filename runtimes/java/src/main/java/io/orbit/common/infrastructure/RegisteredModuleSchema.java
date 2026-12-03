package io.orbit.common.infrastructure;

public record RegisteredModuleSchema(
        String moduleName,
        String schemaName,
        String dbContext) {
}
