package io.modularmonolith.common;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Brings a module's schema up to date: first the baseline {@code db/<schema>.sql}, then the numbered migrations
 * {@code db/<schema>/0002_name.sql}, {@code 0003_name.sql}, ... in order. Each one runs once per database, in its own
 * transaction together with its row in {@code <schema>."__EFMigrationsHistory"}, the table EF Core uses, so any
 * runtime can start on a database another runtime created. A migration that was edited after it was applied is an error.
 */
public final class ModuleSchemaScript {
    /** Serialises schema migrations across every runtime and instance that shares the database. */
    public static final String MIGRATION_LOCK_KEY = "modular-monolith:migrations";

    /** The history row that the baseline itself records, the one EF Core writes for InitialCreate. */
    private static final Pattern BASELINE_ID = Pattern.compile(
            "\"__EFMigrationsHistory\" \\(migration_id, product_version\\)\\s+VALUES \\('([^']+)'");
    private static final Pattern MIGRATION_FILE = Pattern.compile("(\\d{4}_[a-z0-9_]+)\\.sql");

    record Migration(String id, String sql) {
        /**
         * SHA-256 of the SQL without surrounding whitespace and with LF line endings, so a Windows checkout and
         * every runtime get the same value.
         */
        String checksum() {
            String normalized = sql.replace("\r\n", "\n").replaceAll("\\A[ \\t\\n]+|[ \\t\\n]+\\z", "");
            try {
                return HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256").digest(normalized.getBytes(StandardCharsets.UTF_8)));
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private ModuleSchemaScript() {
    }

    public static void apply(JdbcTemplate jdbc, String schema) {
        apply(jdbc, schema, ModuleSchemaScript.class.getClassLoader());
    }

    /** Reads the schema files from {@code classLoader}. */
    public static void apply(JdbcTemplate jdbc, String schema, ClassLoader classLoader) {
        List<Migration> migrations = load(schema, classLoader);
        for (Migration migration : migrations) {
            jdbc.execute((ConnectionCallback<Void>) con -> {
                applyInTransaction(con, schema, migration, migrations.size() + 1);
                return null;
            });
        }
    }

    /** The baseline followed by the numbered migrations, which must run from 0002 without gaps. */
    private static List<Migration> load(String schema, ClassLoader classLoader) {
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver(classLoader);
        List<Migration> migrations = new ArrayList<>();
        try {
            String baseline = resolver.getResource("classpath:db/" + schema + ".sql")
                    .getContentAsString(StandardCharsets.UTF_8);
            Matcher baselineId = BASELINE_ID.matcher(baseline);
            if (!baselineId.find()) {
                throw new IllegalStateException(
                        "db/" + schema + ".sql must end by inserting its own id into \"__EFMigrationsHistory\".");
            }
            migrations.add(new Migration(baselineId.group(1), baseline));

            Resource[] files = resolver.getResources("classpath*:db/" + schema + "/*.sql");
            Arrays.sort(files, Comparator.comparing(Resource::getFilename));
            for (Resource file : files) {
                String number = "%04d".formatted(migrations.size() + 1);
                Matcher name = MIGRATION_FILE.matcher(file.getFilename());
                if (!name.matches() || !name.group(1).startsWith(number + "_")) {
                    throw new IllegalStateException("Unexpected migration file db/" + schema + "/" + file.getFilename()
                            + ": migrations are named NNNN_snake_case_name.sql and numbered from 0002 without gaps or "
                            + "duplicates, so the next one here is " + number + "_<name>.sql.");
                }
                migrations.add(new Migration(name.group(1), file.getContentAsString(StandardCharsets.UTF_8)));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return migrations;
    }

    private static void applyInTransaction(Connection con, String schema, Migration migration, int nextNumber)
            throws SQLException {
        boolean autoCommit = con.getAutoCommit();
        con.setAutoCommit(false);
        try {
            applyUnderLock(con, schema, migration, nextNumber);
            con.commit();
        } catch (SQLException | RuntimeException e) {
            con.rollback();
            throw e;
        } finally {
            con.setAutoCommit(autoCommit);
        }
    }

    /**
     * Runs one migration unless the history already holds it. The advisory lock lasts until the transaction ends and
     * the history is read under it, so of several instances starting together one runs it.
     */
    private static void applyUnderLock(Connection con, String schema, Migration migration, int nextNumber)
            throws SQLException {
        String history = "\"" + schema + "\".\"__EFMigrationsHistory\"";
        // EF Core creates the history table without this column and names the columns it writes, so it is not affected.
        String addChecksum =
                "ALTER TABLE " + history + " ADD COLUMN IF NOT EXISTS checksum character varying(64) NULL";
        String checksum = migration.checksum();

        try (Statement statement = con.createStatement()) {
            try (PreparedStatement lock =
                    con.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")) {
                lock.setString(1, MIGRATION_LOCK_KEY);
                lock.execute();
            }

            if (exists(con, history)) {
                statement.execute(addChecksum);
                try (PreparedStatement select =
                        con.prepareStatement("SELECT checksum FROM " + history + " WHERE migration_id = ?")) {
                    select.setString(1, migration.id());
                    try (ResultSet applied = select.executeQuery()) {
                        if (applied.next()) {
                            String appliedChecksum = applied.getString(1);
                            if (appliedChecksum != null && !appliedChecksum.equals(checksum)) {
                                throw new IllegalStateException(editedMessage(schema, migration, nextNumber));
                            }
                            if (appliedChecksum == null) {
                                // Applied by EF Core or by a version that kept no checksums.
                                recordApplied(con, history, migration.id(), checksum);
                            }
                            return;
                        }
                    }
                }
            }

            try {
                statement.execute(migration.sql());
            } catch (SQLException e) {
                throw new IllegalStateException("Schema '" + schema + "': migration " + migration.id()
                        + " failed and was rolled back: " + e.getMessage(), e);
            }
            statement.execute(addChecksum);
            recordApplied(con, history, migration.id(), checksum);
        }
    }

    private static boolean exists(Connection con, String table) throws SQLException {
        try (PreparedStatement select = con.prepareStatement("SELECT to_regclass(?) IS NOT NULL")) {
            select.setString(1, table);
            try (ResultSet result = select.executeQuery()) {
                return result.next() && result.getBoolean(1);
            }
        }
    }

    /** Writes the history row, or only its checksum when the row exists: the baseline inserts its own. */
    private static void recordApplied(Connection con, String history, String id, String checksum) throws SQLException {
        try (PreparedStatement insert = con.prepareStatement("INSERT INTO " + history
                + " (migration_id, product_version, checksum) VALUES (?, 'sql', ?)"
                + " ON CONFLICT (migration_id) DO UPDATE SET checksum = EXCLUDED.checksum")) {
            insert.setString(1, id);
            insert.setString(2, checksum);
            insert.executeUpdate();
        }
    }

    private static String editedMessage(String schema, Migration migration, int nextNumber) {
        return "Schema '" + schema + "': migration " + migration.id() + " was edited after this database applied it, so "
                + "the edit was not applied. Restore the original file and put the change in a new migration ("
                + "%04d".formatted(nextNumber) + "_<name>). Only if this is a disposable local database, recreate it "
                + "instead.";
    }
}
