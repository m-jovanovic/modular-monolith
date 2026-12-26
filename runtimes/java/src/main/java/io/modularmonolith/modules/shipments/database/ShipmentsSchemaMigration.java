package io.modularmonolith.modules.shipments.database;

import io.modularmonolith.common.ModuleSchemaMigration;
import io.modularmonolith.common.ModuleSchemaScript;
import org.springframework.jdbc.core.JdbcTemplate;

public record ShipmentsSchemaMigration(JdbcTemplate jdbc) implements ModuleSchemaMigration {
    public static final String SCHEMA = "shipments";

    @Override
    public String moduleName() {
        return "Shipments";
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
