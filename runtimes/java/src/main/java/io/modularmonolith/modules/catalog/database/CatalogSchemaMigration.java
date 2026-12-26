package io.modularmonolith.modules.catalog.database;

import io.modularmonolith.common.ModuleSchemaMigration;
import io.modularmonolith.common.ModuleSchemaScript;
import org.springframework.jdbc.core.JdbcTemplate;

public record CatalogSchemaMigration(JdbcTemplate jdbc) implements ModuleSchemaMigration {
    public static final String SCHEMA = "catalog";

    @Override
    public String moduleName() {
        return "Catalog";
    }

    @Override
    public String schemaName() {
        return SCHEMA;
    }

    @Override
    public void migrate() {
        ModuleSchemaScript.apply(jdbc, SCHEMA);
    }
}
