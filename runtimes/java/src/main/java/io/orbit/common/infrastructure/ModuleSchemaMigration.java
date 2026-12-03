package io.orbit.common.infrastructure;

public interface ModuleSchemaMigration {
    String moduleName();

    String schemaName();

    void migrate();
}
