package io.modularmonolith.modules.users.database;

import io.modularmonolith.common.ModuleSchemaMigration;
import io.modularmonolith.common.ModuleSchemaScript;
import org.springframework.jdbc.core.JdbcTemplate;

public record UsersSchemaMigration(JdbcTemplate jdbc) implements ModuleSchemaMigration {
    public static final String SCHEMA = "users";

    @Override
    public String moduleName() {
        return "Users";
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
