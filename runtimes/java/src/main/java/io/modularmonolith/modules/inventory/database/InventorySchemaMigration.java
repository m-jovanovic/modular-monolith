package io.modularmonolith.modules.inventory.database;

import io.modularmonolith.common.ModuleSchemaMigration;
import io.modularmonolith.common.ModuleSchemaScript;
import org.springframework.jdbc.core.JdbcTemplate;

public record InventorySchemaMigration(JdbcTemplate jdbc) implements ModuleSchemaMigration {
    public static final String SCHEMA = "inventory";

    @Override
    public String moduleName() {
        return "Inventory";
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
