package io.modularmonolith.common.infrastructure;

public interface ModuleSchemaMigration {
    String moduleName();

    String schemaName();

    void migrate();
}
