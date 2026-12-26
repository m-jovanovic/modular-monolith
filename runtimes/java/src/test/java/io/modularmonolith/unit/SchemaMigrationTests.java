package io.modularmonolith.unit;

import io.modularmonolith.TestDatabase;
import io.modularmonolith.common.AppEnvironmentConfig;
import io.modularmonolith.common.ModuleSchemaScript;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The migration runner, on schema files written to a temporary classpath folder. */
class SchemaMigrationTests {
    private static final String SCHEMA = "migration_test";
    private static final String BASELINE = """
            CREATE SCHEMA IF NOT EXISTS migration_test;
            CREATE TABLE IF NOT EXISTS migration_test."__EFMigrationsHistory" (
                migration_id character varying(150) NOT NULL PRIMARY KEY,
                product_version character varying(32) NOT NULL
            );
            CREATE TABLE IF NOT EXISTS migration_test.widgets (id integer PRIMARY KEY, legacy text NULL);
            INSERT INTO migration_test."__EFMigrationsHistory" (migration_id, product_version)
            VALUES ('20260101000000_InitialCreate', '11.0.0')
            ON CONFLICT DO NOTHING;
            """;
    private static final String ADD_COLOR =
            "ALTER TABLE migration_test.widgets ADD COLUMN color text NOT NULL DEFAULT 'red';\n-- end\n";
    private static final String DROP_LEGACY = "ALTER TABLE migration_test.widgets DROP COLUMN legacy;\n"
            + "INSERT INTO migration_test.widgets (id) VALUES (100);";
    private static final String FAILS_HALFWAY =
            "INSERT INTO migration_test.widgets (id) VALUES (200);\nSELECT 1 / 0;";

    @TempDir
    private Path temp;

    private void migrate(JdbcTemplate jdbc, String baseline, Map<String, String> files) {
        try {
            Path root = Files.createTempDirectory(temp, "classpath");
            Path folder = Files.createDirectories(root.resolve("db").resolve(SCHEMA));
            Files.writeString(root.resolve("db").resolve(SCHEMA + ".sql"), baseline);
            for (Map.Entry<String, String> file : files.entrySet()) {
                Files.writeString(folder.resolve(file.getKey()), file.getValue());
            }
            try (URLClassLoader classpath = new URLClassLoader(new URL[] {root.toUri().toURL()}, null)) {
                ModuleSchemaScript.apply(jdbc, SCHEMA, classpath);
            }
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void testsRequireAnExplicitTargetAndRejectConflictingApplicationSettings() {
        String testUrl = "postgres://tester:password@test_db:5433/isolated";
        Map<String, String> env = new HashMap<>(Map.of(
                "ASPNETCORE_ENVIRONMENT", "Development",
                "SPRING_DATASOURCE_URL", "jdbc:postgresql://db:5433/application"));
        for (String invalid : List.of("", " ", "invalid", "postgres://db", "postgres:///isolated", "postgres://bad host/db")) {
            env.put("APP_TEST_DATABASE_URL", invalid);
            assertThrows(IllegalStateException.class, () -> TestDatabase.config(env));
        }
        env.put("APP_TEST_DATABASE_URL", testUrl);
        assertEquals(AppEnvironmentConfig.parseDatabaseConnection(testUrl, null), TestDatabase.config(env).database());

        env.put("DATABASE_URL", "postgres://admin:password@db:5433/application");
        IllegalStateException conflict = assertThrows(IllegalStateException.class, () -> TestDatabase.config(env));
        assertTrue(conflict.getMessage().contains("DATABASE_URL conflicts with APP_TEST_DATABASE_URL"));
        env.put("DATABASE_URL", testUrl);
        assertEquals(AppEnvironmentConfig.parseDatabaseConnection(testUrl, null), TestDatabase.config(env).database());
    }

    @Test
    void filesMustBeNumberedFrom0002WithoutGaps() {
        Map.of(
                "0003_b.sql", List.of("0003_b.sql"),
                "0002_b.sql", List.of("0002_a.sql", "0002_b.sql"),
                "0004_c.sql", List.of("0002_a.sql", "0004_c.sql"),
                "0001_a.sql", List.of("0001_a.sql"),
                "0002-A.sql", List.of("0002-A.sql"),
                "color.sql", List.of("color.sql")).forEach((unexpected, names) -> {
                    Map<String, String> files = new HashMap<>();
                    names.forEach(name -> files.put(name, ADD_COLOR));
                    Exception e = assertThrows(IllegalStateException.class, () -> migrate(null, BASELINE, files));
                    assertTrue(e.getMessage().contains("Unexpected migration file db/migration_test/" + unexpected),
                            e.getMessage());
                });
    }

    @Test
    void aBaselineMustRecordItsOwnId() {
        Exception e = assertThrows(IllegalStateException.class,
                () -> migrate(null, "CREATE SCHEMA migration_test;", Map.of()));
        assertTrue(e.getMessage().contains("must end by inserting its own id"), e.getMessage());
    }

    @Nested
    @EnabledIfEnvironmentVariable(named = "APP_TEST_DATABASE_URL", matches = ".*\\S.*")
    class OnPostgres {
        private JdbcTemplate jdbc;

        @BeforeEach
        void connect() {
            AppEnvironmentConfig.DatabaseConnectionSpec db = TestDatabase.config(System.getenv()).database();
            jdbc = new JdbcTemplate(new DriverManagerDataSource(db.jdbcUrl(), db.username(), db.password()));
            dropSchema();
        }

        @AfterEach
        void dropSchema() {
            if (jdbc != null) {
                jdbc.execute("DROP SCHEMA IF EXISTS migration_test CASCADE");
            }
        }

        private String applied() {
            return value("SELECT string_agg(migration_id, ',' ORDER BY migration_id) "
                    + "FROM migration_test.\"__EFMigrationsHistory\"");
        }

        private String widgets() {
            return value("SELECT coalesce(string_agg(id::text, ',' ORDER BY id), '') FROM migration_test.widgets");
        }

        private String value(String sql) {
            return jdbc.queryForObject(sql, String.class);
        }

        @Test
        void migrationsRunInOrderOnAFreshDatabaseAndOnlyOnce() {
            Map<String, String> files = Map.of("0002_add_color.sql", ADD_COLOR, "0003_drop_legacy.sql", DROP_LEGACY);
            migrate(jdbc, BASELINE, files);
            assertEquals("0002_add_color,0003_drop_legacy,20260101000000_InitialCreate", applied());
            assertEquals("3", value(
                    "SELECT count(*) FROM migration_test.\"__EFMigrationsHistory\" WHERE length(checksum) = 64"));

            // No additive statement can run twice, and re-running the baseline would recreate what they dropped.
            migrate(jdbc, BASELINE, files);
            assertEquals("100", widgets());
            assertEquals("color,id", value("SELECT string_agg(column_name, ',' ORDER BY column_name) "
                    + "FROM information_schema.columns "
                    + "WHERE table_schema = 'migration_test' AND table_name = 'widgets'"));
        }

        @Test
        void anExistingDatabaseKeepsItsRowsAndGetsOnlyTheNewMigration() {
            // What EF Core or an older version leaves behind: the baseline, no checksum column, and a migration this
            // runtime does not know.
            jdbc.execute(BASELINE);
            jdbc.execute("INSERT INTO migration_test.widgets (id) VALUES (1), (2)");
            jdbc.execute("INSERT INTO migration_test.\"__EFMigrationsHistory\" "
                    + "VALUES ('20270101000000_AddedByEfCore', '11.0.0')");

            migrate(jdbc, BASELINE, Map.of("0002_add_color.sql", ADD_COLOR));
            assertEquals("1,2", widgets());
            assertEquals("red,red", value("SELECT string_agg(color, ',') FROM migration_test.widgets"));
            assertEquals("0002_add_color,20260101000000_InitialCreate,20270101000000_AddedByEfCore", applied());
            assertEquals("20270101000000_AddedByEfCore", value(
                    "SELECT migration_id FROM migration_test.\"__EFMigrationsHistory\" WHERE checksum IS NULL"));
        }

        @Test
        void anEditedMigrationIsRefusedAndLineEndingsAreNotAnEdit() {
            migrate(jdbc, BASELINE, Map.of("0002_add_color.sql", ADD_COLOR));
            migrate(jdbc, BASELINE.replace("\n", "\r\n"),
                    Map.of("0002_add_color.sql", ADD_COLOR.replace("\n", "\r\n")));

            assertRefused("0002_add_color", BASELINE, ADD_COLOR.replace("red", "blue"));
            assertRefused("20260101000000_InitialCreate",
                    BASELINE.replace("legacy text", "legacy integer"), ADD_COLOR);
        }

        private void assertRefused(String edited, String baseline, String color) {
            Exception e = assertThrows(IllegalStateException.class,
                    () -> migrate(jdbc, baseline, Map.of("0002_add_color.sql", color)));
            for (String part : List.of(
                    "migration_test", edited + " was edited", "0003_<name>", "disposable local database")) {
                assertTrue(e.getMessage().contains(part), e.getMessage());
            }
        }

        @Test
        void aFailingMigrationRollsBackAndKeepsTheEarlierOnes() {
            Exception e = assertThrows(IllegalStateException.class, () -> migrate(jdbc, BASELINE,
                    Map.of("0002_add_color.sql", ADD_COLOR, "0003_fails.sql", FAILS_HALFWAY)));
            assertTrue(e.getMessage().contains("0003_fails failed and was rolled back"), e.getMessage());
            assertEquals("0002_add_color,20260101000000_InitialCreate", applied());
            assertEquals("", widgets());

            migrate(jdbc, BASELINE, Map.of("0002_add_color.sql", ADD_COLOR, "0003_fails.sql", DROP_LEGACY));
            assertEquals("100", widgets());
        }

        @Test
        void instancesStartingTogetherApplyEachMigrationOnce() throws Exception {
            Map<String, String> files = Map.of("0002_add_color.sql", ADD_COLOR, "0003_drop_legacy.sql", DROP_LEGACY);
            try (ExecutorService instances = Executors.newFixedThreadPool(4)) {
                List<Future<?>> starts = new ArrayList<>();
                for (int i = 0; i < 4; i++) {
                    starts.add(instances.submit(() -> migrate(jdbc, BASELINE, files)));
                }
                for (Future<?> start : starts) {
                    start.get();
                }
            }
            assertEquals("0002_add_color,0003_drop_legacy,20260101000000_InitialCreate", applied());
            assertEquals("100", widgets());
        }
    }
}
