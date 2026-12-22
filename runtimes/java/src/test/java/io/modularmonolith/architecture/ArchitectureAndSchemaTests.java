package io.modularmonolith.architecture;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.library.dependencies.SlicesRuleDefinition;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArchitectureAndSchemaTests {
    private static final Path MODULES_DIR = Path.of("src", "main", "java", "io", "modularmonolith", "modules");

    private static final List<String> MODULE_PARTS = List.of("contracts", "domain", "features", "database");

    private static final Pattern SCHEMA_CONSTANT_PATTERN =
            Pattern.compile("\\bfinal\\s+String\\s+SCHEMA\\s*=\\s*\"([^\"]*)\"");

    // Comments, """ text blocks, char literals and ordinary strings.
    private static final Pattern TEXT_PATTERN = Pattern.compile(
            "//[^\\n]*|/\\*.*?\\*/|\"\"\"[ \\t\\f]*\\R(.*?)(?<!\\\\)\"\"\"|'(?:\\\\.|[^'\\\\])++'|\"((?:\\\\.|[^\"\\\\])*+)\"",
            Pattern.DOTALL);

    /** Strings joined with {@code +}, possibly around names and simple calls. */
    private static final Pattern CONCATENATION_PATTERN =
            Pattern.compile("\"\\d+\"(?:\\s*\\+\\s*(?:\"\\d+\"|[\\w.]+(?:\\([^()]*\\))?))*+");

    private static final Pattern MODULE_PATH_PATTERN = Pattern.compile(
            "\\bio\\s*\\.\\s*modularmonolith\\s*\\.\\s*modules\\s*\\.\\s*(?<module>\\w+)(?:\\s*\\.\\s*(?<part>\\w+|\\*))?");

    /**
     * Tables the host (composition root) may name in SQL: catalog views for the startup and readiness checks, and
     * the module outboxes it waits on after seeding. Anything else in {@code api/} fails the scan.
     */
    private static final Set<String> HOST_SQL_TABLES = Set.of(
            "information_schema.tables",
            "information_schema.schemata",
            "users.outbox_messages",
            "catalog.outbox_messages");

    private static final String IDENT = "(?:\"[^\"]+\"|[a-zA-Z_]\\w*)";
    private static final Pattern SQL_NOISE = sqlPattern("'(?:''|[^'])*+'|--[^\\n]*|/\\*.*?\\*/");
    private static final Pattern SQL_DISTINCT_FROM = sqlPattern("\\bIS\\s+(?:NOT\\s+)?DISTINCT\\s+FROM\\b");
    private static final Pattern SQL_GROUP = sqlPattern(
            "(\\b(?:FROM|JOIN|EXTRACT|SUBSTRING|TRIM|OVERLAY)\\s*)?\\(([^()]*)\\)");
    private static final Pattern SQL_SUBQUERY = sqlPattern("^\\s*(?:SELECT|WITH|VALUES)\\b");
    private static final Pattern SQL_CTE = sqlPattern("(?:\\bWITH\\s+(?:RECURSIVE\\s+)?|,\\s*)(IDENT)\\s*(?:\\[\\]\\s*)?"
            + "AS\\s+(?:(?:NOT\\s+)?MATERIALIZED\\s+)?\\[\\]");
    private static final Pattern SQL_CLAUSE_END = sqlPattern("[\\s\\]'](?:WHERE|GROUP|HAVING|ORDER|LIMIT|OFFSET|FETCH|FOR"
            + "|UNION|INTERSECT|EXCEPT|RETURNING|WINDOW|SET|VALUES|SELECT)\\b|;");
    private static final Pattern SQL_CLAUSE_START = sqlPattern("\\b(?:FROM|JOIN|MERGE\\s+INTO)\\b");
    private static final Pattern SQL_SOURCE = sqlPattern("(?:,|\\b(?:FROM|JOIN|USING)\\b)\\s*(?:(?:ONLY|LATERAL)\\s+)?"
            + "(IDENT)(?:\\s*\\.\\s*(IDENT))?(\\s*\\[\\])?");
    private static final Pattern SQL_TARGET = sqlPattern("(\\b(?:FOR|KEY|DO|ON)\\s+)?\\b(?:INTO|UPDATE|REFERENCES"
            + "|TRUNCATE(?:\\s+TABLE)?|(?:CREATE|ALTER|DROP|LOCK)\\s+TABLE(?:\\s+IF(?:\\s+NOT)?\\s+EXISTS)?"
            + "|INDEX\\s+(?:CONCURRENTLY\\s+)?(?:IF\\s+NOT\\s+EXISTS\\s+)?IDENT\\s+ON)"
            + "\\s+(?:ONLY\\s+)?(IDENT)(?:\\s*\\.\\s*(IDENT))?");
    private static final Set<String> SQL_NOT_A_TABLE = Set.of("SET", "ON", "OR", "OF", "ONLY", "LATERAL");

    private static Pattern sqlPattern(String regex) {
        return Pattern.compile(regex.replace("IDENT", IDENT), Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    }

    // Schema files (db/<schema>.sql and the numbered migrations) are scanned as text, with comments, string literals and
    // the uses of FROM and UPDATE that name no table removed first.
    private static final Pattern SCHEMA_FILE_NOISE = Pattern.compile("(?s)--[^\\n]*|/\\*.*?\\*/|'(?:[^']|'')*'");
    private static final Pattern SCHEMA_FILE_NO_REFERENCE = Pattern.compile(
            "(?i)\\b(?:(?:ON|DO|FOR|KEY|BEFORE|AFTER|OR)\\s+UPDATE|DISTINCT\\s+FROM|EXTRACT\\s*\\(\\s*\\w+\\s+FROM)\\b");
    private static final Pattern SCHEMA_FILE_CTE = Pattern.compile(
            "(?i)\\b(\\w+)\\s+AS\\s+(?:(?:NOT\\s+)?MATERIALIZED\\s+)?\\(");
    private static final Pattern SCHEMA_FILE_TABLE = Pattern.compile(
            "(?i)\\b(FROM|JOIN|(?:INSERT|MERGE)\\s+INTO|UPDATE|REFERENCES|TRUNCATE(?:\\s+TABLE)?"
                    + "|(?:TABLE|VIEW|SEQUENCE|(?:DROP|ALTER)\\s+INDEX)(?:\\s+IF\\s+(?:NOT\\s+)?EXISTS)?|INDEX\\b[^;()]*?\\sON)"
                    + "(?:\\s+ONLY)?\\s+([a-z_]\\w*(?:\\.\\w+)?)(\\s*\\()?");

    private static JavaClasses importedClasses;

    /**
     * Every module on disk: its package under {@code modules/} and the schema it declares as {@code SCHEMA} (package
     * {@code purchaseorders} can own schema {@code purchase_orders}). Nothing registers a module here, so a new
     * package is under every rule at once.
     */
    private static Map<String, String> discoverModules(Path modulesDir) throws IOException {
        Map<String, String> schemas = new TreeMap<>();
        for (Path path : list(modulesDir)) {
            String module = path.getFileName().toString();
            if (!Files.isDirectory(path)) {
                assertFalse(module.endsWith(".java"), path + " is outside every module: move it into a module package.");
                continue;
            }
            Set<String> found = new TreeSet<>();
            for (Path dir : List.of(path, path.resolve("database"))) {
                for (Path file : list(dir)) {
                    if (file.toString().endsWith(".java")) {
                        SCHEMA_CONSTANT_PATTERN.matcher(Files.readString(file)).results().forEach(m -> found.add(m.group(1)));
                    }
                }
            }
            String schema = String.join(",", found);
            assertTrue(schema.matches("[a-z][a-z0-9_]*") && !schema.equals("public"),
                    "Module '" + module + "' declares schemas " + found + ": declare exactly one snake_case schema, never "
                            + "'public', by adding 'public static final String SCHEMA = \"<schema>\";' to its migration in "
                            + path.resolve("database"));
            assertFalse(schemas.containsValue(schema),
                    "Module '" + module + "' declares schema '" + schema + "', which another module already owns.");
            schemas.put(module, schema);
        }
        assertFalse(schemas.isEmpty(), "No modules found under " + modulesDir);
        return schemas;
    }

    private static List<Path> list(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> children = Files.list(dir)) {
            return children.sorted().toList();
        }
    }

    static Set<String> moduleNames() throws IOException {
        return discoverModules(MODULES_DIR).keySet();
    }

    @BeforeAll
    static void importProductionClasses() {
        importedClasses = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                // javac compiles package-info.java to a synthetic interface, which is not a declared one.
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_PACKAGE_INFOS)
                .importPackages("io.modularmonolith");
        assertFalse(importedClasses.isEmpty(), "Expected io.modularmonolith production classes to be imported.");
    }

    @ParameterizedTest
    @MethodSource("moduleNames")
    void moduleShouldOnlyDependOnOtherModulesContracts(String module) throws IOException {
        List<String> forbidden = new ArrayList<>();
        for (String other : moduleNames()) {
            if (other.equals(module)) {
                continue;
            }
            forbidden.add("io.modularmonolith.modules." + other);
            forbidden.add("io.modularmonolith.modules." + other + ".domain..");
            forbidden.add("io.modularmonolith.modules." + other + ".features..");
            forbidden.add("io.modularmonolith.modules." + other + ".database..");
        }

        if (forbidden.isEmpty()) {
            return;
        }

        noClasses()
                .that().resideInAPackage("io.modularmonolith.modules." + module + "..")
                .should().dependOnClassesThat().resideInAnyPackage(forbidden.toArray(String[]::new))
                .check(importedClasses);
    }

    /** javac inlines another class's constants and leaves nothing in the bytecode, so the source is checked too. */
    @ParameterizedTest
    @MethodSource("moduleNames")
    void moduleSourceOnlyNamesOtherModulesContracts(String module) throws IOException {
        assertEquals(Set.of(), foreignModulePaths(MODULES_DIR.resolve(module), module, moduleNames()));
    }

    /** Every {@code io.modularmonolith.modules.<other>} in the sources that is not under its contracts. */
    private static Set<String> foreignModulePaths(Path dir, String own, Set<String> modules) throws IOException {
        Set<String> violations = new LinkedHashSet<>();
        for (Path file : javaFiles(dir)) {
            JavaSource source = JavaSource.read(file);
            Matcher path = MODULE_PATH_PATTERN.matcher(source.code() + "\n" + String.join("\n", source.literals()));
            while (path.find()) {
                String other = path.group("module");
                if (!other.equals(own) && modules.contains(other) && !"contracts".equals(path.group("part"))) {
                    violations.add("Module isolation violation in " + file + ": uses "
                            + path.group().replaceAll("\\s", "") + "; only the contracts of '" + other + "' are allowed");
                }
            }
        }
        return violations;
    }

    @Test
    void hostSourceNamesNoModuleInternals() throws IOException {
        for (Path file : javaFiles(Path.of("src", "main", "java", "io", "modularmonolith", "api"))) {
            Matcher path = MODULE_PATH_PATTERN.matcher(JavaSource.read(file).code());
            while (path.find()) {
                String part = path.group("part");
                assertFalse(MODULE_PARTS.contains(part) && !"contracts".equals(part),
                        "Host boundary violation in " + file + ": uses " + path.group() + "; use the module root or contracts.");
            }
        }
    }

    private static List<Path> javaFiles(Path dir) throws IOException {
        try (Stream<Path> files = Files.walk(dir)) {
            return files.filter(p -> p.toString().endsWith(".java")).sorted().toList();
        }
    }

    @ParameterizedTest
    @MethodSource("moduleNames")
    void moduleHasOnlyRootContractsDomainFeaturesAndDatabasePackages(String module) throws IOException {
        assertEquals(List.of(), layoutViolations(MODULES_DIR.resolve(module)));
    }

    private static List<String> layoutViolations(Path moduleDir) throws IOException {
        List<String> violations = new ArrayList<>();
        for (String part : MODULE_PARTS) {
            if (!Files.isDirectory(moduleDir.resolve(part))) {
                violations.add("Module package is missing: add " + moduleDir.resolve(part));
            }
        }
        list(moduleDir).stream()
                .filter(p -> Files.isDirectory(p) && !MODULE_PARTS.contains(p.getFileName().toString()))
                .forEach(p -> violations.add("Unexpected package " + p + ": a module only holds " + MODULE_PARTS));
        return violations;
    }

    @Test
    void hostOnlyUsesModuleRootsAndContracts() {
        noClasses()
                .that().resideInAPackage("io.modularmonolith.api..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "io.modularmonolith.modules..domain..",
                        "io.modularmonolith.modules..features..",
                        "io.modularmonolith.modules..database..")
                .check(importedClasses);
        noClasses()
                .that().resideInAPackage("io.modularmonolith.common..")
                .should().dependOnClassesThat().resideInAnyPackage("io.modularmonolith.modules..", "io.modularmonolith.api..")
                .check(importedClasses);
    }

    @Test
    void contractsShouldNeverDependOnModuleInternals() {
        noClasses()
                .that().resideInAPackage("io.modularmonolith.modules..contracts..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "io.modularmonolith.modules.*",
                        "io.modularmonolith.modules..domain..",
                        "io.modularmonolith.modules..features..",
                        "io.modularmonolith.modules..database..",
                        "org.springframework..",
                        "java.sql..",
                        "javax.sql..")
                .check(importedClasses);
    }

    @Test
    void domainShouldBePureJavaWithZeroFrameworkOrSqlDependencies() {
        noClasses()
                .that().resideInAnyPackage("io.modularmonolith.common.domain..", "io.modularmonolith.modules..domain..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "io.modularmonolith.common.auth..",
                        "io.modularmonolith.common.eventbus..",
                        "io.modularmonolith.common.outbox..",
                        "io.modularmonolith.common.inbox..",
                        "io.modularmonolith.common.telemetry..",
                        "io.modularmonolith.common.web..",
                        "io.modularmonolith.modules.*",
                        "io.modularmonolith.modules..features..",
                        "io.modularmonolith.modules..database..",
                        "io.modularmonolith.modules..contracts..",
                        "org.springframework..",
                        "jakarta..",
                        "java.sql..",
                        "javax.sql..")
                .check(importedClasses);
    }

    @Test
    void featuresShouldNotDependOnModuleRootsHostOrSqlDrivers() {
        noClasses()
                .that().resideInAPackage("io.modularmonolith.modules..features..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "io.modularmonolith.modules.*",
                        "io.modularmonolith.api..",
                        "org.springframework.jdbc..",
                        "java.sql..",
                        "javax.sql..")
                .check(importedClasses);
    }

    @Test
    void databaseShouldNotDependOnFeaturesModuleRootsHttpOrHost() {
        noClasses()
                .that().resideInAPackage("io.modularmonolith.modules..database..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "io.modularmonolith.modules.*",
                        "io.modularmonolith.modules..features..",
                        "io.modularmonolith.api..",
                        "io.modularmonolith.common.web..",
                        "org.springframework.web..",
                        "jakarta.servlet..")
                .check(importedClasses);
    }

    @Test
    void featuresAndDatabaseDeclareNoServiceInterfaces() {
        noClasses()
                .that().resideInAnyPackage("io.modularmonolith.modules..features..", "io.modularmonolith.modules..database..")
                .should().beInterfaces()
                .because("handlers, repositories and the module database are concrete classes")
                .check(importedClasses);
    }

    @Test
    void onlyFeaturesDefineHttpEndpoints() {
        noClasses()
                .that().resideInAPackage("io.modularmonolith.modules..")
                .and().resideOutsideOfPackage("io.modularmonolith.modules..features..")
                .should().dependOnClassesThat().resideInAnyPackage("org.springframework.web..", "jakarta.servlet..")
                .check(importedClasses);
    }

    private static final java.util.Set<String> ALLOWED_COMMON_SEAMS = java.util.Set.of(
            // Implemented by two transports (in-memory, RabbitMQ).
            "io.modularmonolith.common.eventbus.IEventBus",
            // Implemented by the modules.
            "io.modularmonolith.common.eventbus.IIntegrationEvent",
            "io.modularmonolith.common.eventbus.IIntegrationEventHandler",
            "io.modularmonolith.common.domain.IDomainEvent",
            "io.modularmonolith.common.outbox.IDomainEventHandler",
            "io.modularmonolith.common.auth.IPermissionService",
            "io.modularmonolith.common.ModuleSchemaMigration",
            // No-op and OTLP exporters.
            "io.modularmonolith.common.telemetry.TraceContext$Exporter");

    @Test
    void interfacesOnlyExistInContractsOrAsCommonSeams() {
        List<String> offenders = importedClasses.stream()
                .filter(c -> c.isInterface() && !c.isAnnotation())
                .map(c -> c.getName())
                .filter(name -> !name.matches("io\\.modularmonolith\\.modules\\.\\w+\\.contracts\\..*"))
                .filter(name -> !ALLOWED_COMMON_SEAMS.contains(name))
                .sorted()
                .toList();
        assertTrue(offenders.isEmpty(),
                "Interfaces are only allowed in a module's contracts or as common seams with several implementations: "
                        + offenders);
    }

    @Test
    void noRepositoryServiceOrUnitOfWorkClasses() {
        List<String> offenders = importedClasses.stream()
                .map(c -> c.getSimpleName())
                .filter(n -> n.endsWith("Repository") || n.endsWith("ApplicationService") || n.endsWith("UnitOfWork"))
                .sorted()
                .toList();
        assertTrue(offenders.isEmpty(), "Use the module database class directly, found: " + offenders);
    }

    @Test
    void commonIsOrganizedByConcern() throws IOException {
        Path commonDir = Path.of("src", "main", "java", "io", "modularmonolith", "common");
        List<String> allowed = List.of("auth", "domain", "eventbus", "inbox", "outbox", "telemetry", "web");
        try (Stream<Path> children = Files.list(commonDir)) {
            List<String> unexpected = children
                    .filter(Files::isDirectory)
                    .map(p -> p.getFileName().toString())
                    .filter(name -> !allowed.contains(name))
                    .toList();
            assertTrue(unexpected.isEmpty(), "Unexpected packages in common: " + unexpected);
        }
    }

    @ParameterizedTest
    @MethodSource("moduleNames")
    void sqlLivesOnlyInTheModuleDatabasePackage(String module) throws IOException {
        Path moduleDir = MODULES_DIR.resolve(module);
        Path databaseDir = moduleDir.resolve("database");
        Collection<String> schemas = discoverModules(MODULES_DIR).values();
        for (Path file : javaFiles(moduleDir)) {
            if (file.startsWith(databaseDir)) {
                continue;
            }
            for (String literal : JavaSource.read(file).statements()) {
                assertFalse(
                        looksLikeSqlFragment(literal, schemas) && !referencedTables(literal).isEmpty(),
                        "SQL found in " + file + ". Move it to the module's database package.");
            }
        }
    }

    @Test
    void allAppPackagesShouldBeStrictlyFreeOfCycles() {
        SlicesRuleDefinition.slices()
                .matching("io.modularmonolith.(**)")
                .should().beFreeOfCycles()
                .check(importedClasses);
    }

    @ParameterizedTest
    @MethodSource("moduleNames")
    void moduleSqlStatementsMustExplicitlyPrefixOwnedSchemaAndNeverTouchPublicOrOtherSchemas(String module)
            throws IOException {
        assertEquals(Set.of(), scanSql(MODULES_DIR.resolve(module), module, discoverModules(MODULES_DIR)).violations());
    }

    @Test
    void sqlScannerSeesTheModulesStatements() throws IOException {
        Map<String, String> modules = discoverModules(MODULES_DIR);
        int tableReferences = 0;
        for (String module : modules.keySet()) {
            tableReferences += scanSql(MODULES_DIR.resolve(module), module, modules).tableReferences();
        }
        // A new module may have no SQL yet, but a scan that finds next to none is broken.
        assertTrue(tableReferences >= 5, "Expected the modules' SQL, found only " + tableReferences + " table references");
    }

    private record SqlScan(int tableReferences, Set<String> violations) {
    }

    private static SqlScan scanSql(Path moduleDir, String module, Map<String, String> modules) throws IOException {
        String ownedSchema = modules.get(module);
        Set<String> violations = new LinkedHashSet<>();
        int tableReferences = 0;
        Pattern foreignTable = sqlPattern("\\b(?:FROM|JOIN|USING|INTO|UPDATE)\\s+\"?(?:public|"
                + String.join("|", modules.values()) + ")\"?\\s*\\.\\s*" + IDENT);
        for (Path file : javaFiles(moduleDir)) {
            JavaSource source = JavaSource.read(file);
            for (String literal : source.statements()) {
                if (looksLikeSqlFragment(literal, modules.values())) {
                    tableReferences += verifySqlFragment(literal, ownedSchema, file, violations);
                }
            }
            // SQL assembled some other way, such as StringBuilder.append, still shows a foreign schema.
            Matcher split = foreignTable.matcher(String.join(" ", source.literals()));
            while (split.find()) {
                verifySqlFragment(split.group(), ownedSchema, file, violations);
            }
        }
        return new SqlScan(tableReferences, violations);
    }

    @ParameterizedTest
    @MethodSource("moduleNames")
    void schemaFilesOnlyNameTheirOwnSchema(String module) throws IOException {
        String schema = discoverModules(MODULES_DIR).get(module);
        Path db = Path.of("src", "main", "resources", "db");
        List<Path> files = new ArrayList<>();
        // A new module may have no schema file yet.
        if (Files.exists(db.resolve(schema + ".sql"))) {
            files.add(db.resolve(schema + ".sql"));
        }
        if (Files.isDirectory(db.resolve(schema))) {
            try (Stream<Path> numbered = Files.walk(db.resolve(schema))) {
                numbered.filter(Files::isRegularFile).forEach(files::add);
            }
        }
        for (Path file : files) {
            assertTrue(file.getParent().equals(db) || file.getParent().equals(db.resolve(schema)),
                    file + " is never applied: numbered migrations belong directly in " + db.resolve(schema));
            List<String> references = schemaFileReferences(Files.readString(file));
            List<String> foreign = references.stream().filter(r -> !r.startsWith(schema + ".")).toList();
            assertEquals(List.of(), foreign, file + " names tables outside schema '" + schema + "' or without a schema");
            assertTrue(!file.getParent().equals(db) || !references.isEmpty(), "Expected table references in " + file);
        }
    }

    @Test
    void schemaFileScannerFindsForeignAndUnqualifiedTables() {
        String clean = """
                -- copied from the old notes table
                ALTER TABLE users.users ADD COLUMN note text NOT NULL DEFAULT 'moved from orders';
                ALTER TABLE "users"."user_roles" ADD CONSTRAINT fk FOREIGN KEY (role) REFERENCES users.roles(name)
                    ON UPDATE CASCADE;
                CREATE UNIQUE INDEX IF NOT EXISTS ix_note ON users.users (note) WHERE note IS DISTINCT FROM email;
                WITH recent AS (SELECT id FROM users.users) UPDATE users.users SET note = '' FROM recent;
                INSERT INTO users.roles (name) SELECT * FROM unnest(ARRAY['x'])
                    ON CONFLICT (name) DO UPDATE SET name = 'x';
                """;
        assertEquals(Set.of("users.users", "users.user_roles", "users.roles"), Set.copyOf(schemaFileReferences(clean)));

        Map.of(
                "ALTER TABLE accounts ADD COLUMN note text;", List.of("accounts"),
                "ALTER TABLE IF EXISTS ONLY billing.accounts DROP COLUMN note;", List.of("billing.accounts"),
                "CREATE TABLE public.\"notes\" (id uuid);", List.of("public.notes"),
                "CREATE TABLE users.notes (id uuid REFERENCES accounts (id));", List.of("users.notes", "accounts"),
                "CREATE INDEX ix_note ON accounts (note);", List.of("accounts"),
                "DROP INDEX IF EXISTS ix_note;", List.of("ix_note"),
                "UPDATE users.users u SET note = a.note FROM accounts a;", List.of("users.users", "accounts"),
                "DELETE FROM accounts;", List.of("accounts"),
                "TRUNCATE billing.accounts;", List.of("billing.accounts"))
                .forEach((sql, expected) -> assertEquals(expected, schemaFileReferences(sql), sql));
    }

    /** Every table, view, sequence and index a schema file names, in lowercase and as written (schema.table). */
    private static List<String> schemaFileReferences(String file) {
        String sql = SCHEMA_FILE_NOISE.matcher(file).replaceAll(" ").replace("\"", "");
        sql = SCHEMA_FILE_NO_REFERENCE.matcher(sql).replaceAll(" ");
        Set<String> ctes = new TreeSet<>();
        SCHEMA_FILE_CTE.matcher(sql).results().forEach(m -> ctes.add(m.group(1).toLowerCase(Locale.ROOT)));
        List<String> references = new ArrayList<>();
        Matcher m = SCHEMA_FILE_TABLE.matcher(sql);
        while (m.find()) {
            String reference = m.group(2).toLowerCase(Locale.ROOT);
            boolean reads = m.group(1).equalsIgnoreCase("FROM") || m.group(1).equalsIgnoreCase("JOIN");
            // FROM and JOIN can also name a common table expression or call a function.
            if (!reads || (m.group(3) == null && !ctes.contains(reference))) {
                references.add(reference);
            }
        }
        return references;
    }

    @Test
    void hostSqlIsSchemaQualifiedAndOnlyNamesAllowListedTables() throws IOException {
        Path hostDir = Path.of("src", "main", "java", "io", "modularmonolith", "api");
        Collection<String> schemas = discoverModules(MODULES_DIR).values();
        Set<String> found = new TreeSet<>();
        for (Path file : javaFiles(hostDir)) {
            for (String literal : JavaSource.read(file).statements()) {
                if (!looksLikeSqlFragment(literal, schemas)) {
                    continue;
                }
                for (TableReference table : referencedTables(literal)) {
                    assertFalse(table.schema() == null, "Unqualified SQL table '" + table + "' in " + file + ".");
                    String reference = table.toString().toLowerCase(Locale.ROOT);
                    assertTrue(HOST_SQL_TABLES.contains(reference),
                            "Host SQL in " + file + " names '" + reference + "'. Move it into the owning module, "
                                    + "or add it to HOST_SQL_TABLES if the host really must read it.");
                    found.add(reference);
                }
            }
        }
        assertEquals(new TreeSet<>(HOST_SQL_TABLES), found, "HOST_SQL_TABLES lists tables the host no longer uses.");
    }

    @Test
    void sqlScannerReadsTextBlocksAndOrdinaryLiterals() {
        String source = "class Sample {\n"
                + "    String a = \"\"\"\n        SELECT id\n        FROM public.leak\n        \"\"\";\n"
                + "    String b = \"SELECT 1 FROM orders.orders\";\n"
                + "}\n";
        List<String> statements = JavaSource.of(source).statements();
        assertEquals(2, statements.size(), statements.toString());
        assertTrue(statements.get(0).contains("FROM public.leak"), statements.toString());
        assertEquals("SELECT 1 FROM orders.orders", statements.get(1));
        assertEquals("[public.leak]", referencedTables(statements.get(0)).toString());
    }

    @Test
    void sqlScannerReadsJoinedAndEscapedStringsAndSkipsComments() {
        List<String> statements = JavaSource.of("""
                class Sample {
                    // "SELECT 1 FROM public.comment"
                    char quote = '"';
                    String a = "SELECT id\\nFROM " + "orders" + suffix("x") + " o";
                }
                """).statements();
        assertEquals(1, statements.size(), statements.toString());
        assertEquals("[orders]", referencedTables(statements.get(0)).toString());
    }

    /** A source file without comments and with only an index left of every string, and the strings themselves. */
    private record JavaSource(String code, List<String> literals) {
        static JavaSource read(Path file) throws IOException {
            return of(Files.readString(file));
        }

        static JavaSource of(String source) {
            List<String> literals = new ArrayList<>();
            String code = TEXT_PATTERN.matcher(source).replaceAll(text -> {
                String literal = text.group(1) != null ? text.group(1) : text.group(2);
                if (literal == null) {
                    return " ";
                }
                literals.add(literal.translateEscapes());
                return "\"" + (literals.size() - 1) + "\"";
            });
            return new JavaSource(code, literals);
        }

        /** The strings, with those joined by {@code +} read as one; whatever else is joined in becomes {@code $1}. */
        List<String> statements() {
            List<String> statements = new ArrayList<>();
            Matcher joined = CONCATENATION_PATTERN.matcher(code);
            while (joined.find()) {
                StringBuilder statement = new StringBuilder();
                Matcher operand = Pattern.compile("\"(\\d+)\"|[\\w.]+(?:\\([^()]*\\))?").matcher(joined.group());
                while (operand.find()) {
                    statement.append(operand.group(1) == null ? " $1 " : literals.get(Integer.parseInt(operand.group(1))));
                }
                statements.add(statement.toString());
            }
            return statements;
        }
    }

    /** A table named in SQL; the schema is null when it is unqualified. */
    private record TableReference(String schema, String table) {
        @Override
        public String toString() {
            return schema == null ? table : schema + "." + table;
        }
    }

    /**
     * Every table the SQL names. Commas only separate tables inside a FROM list, so each parenthesised group is read
     * on its own, innermost first, and then replaced by {@code []}: what is left is flat clauses. CTE names and
     * unqualified function calls are not tables.
     */
    private static List<TableReference> referencedTables(String sql) {
        List<TableReference> tables = new ArrayList<>();
        Set<String> ctes = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        String text = SQL_NOISE.matcher(sql).replaceAll(noise -> noise.group().startsWith("'") ? "''" : " ");
        text = SQL_DISTINCT_FROM.matcher(text).replaceAll("=").replace('[', '(').replace(']', ')');
        for (Matcher group = SQL_GROUP.matcher(text); group.find(); group = SQL_GROUP.matcher(text)) {
            String before = group.group(1) == null ? "" : group.group(1);
            String body = group.group(2);
            switch (before.strip().toUpperCase(Locale.ROOT)) {
                // FROM (a JOIN b ON ...) is a list of tables, not a subquery.
                case "FROM", "JOIN" -> readClauses(SQL_SUBQUERY.matcher(body).find() ? body : "FROM " + body, tables, ctes);
                // Any other group: a subquery, a CTE, a column list or call arguments.
                case "" -> readClauses(body, tables, ctes);
                default -> {
                    // EXTRACT(field FROM source) and its kind name no table.
                }
            }
            text = text.substring(0, group.start()) + before + " [] " + text.substring(group.end());
        }
        // A parenthesis without its pair comes from SQL split over several strings.
        readClauses(text.replace("(", " [] ;").replace(")", ";"), tables, ctes);
        tables.removeIf(t -> t.schema() == null && ctes.contains(t.table()));
        return tables;
    }

    private static void readClauses(String text, List<TableReference> tables, Set<String> ctes) {
        SQL_CTE.matcher(text).results().forEach(cte -> ctes.add(cte.group(1).replace("\"", "")));
        for (String clause : SQL_CLAUSE_END.split(text)) {
            Matcher start = SQL_CLAUSE_START.matcher(clause);
            if (!start.find()) {
                continue;
            }
            Matcher source = SQL_SOURCE.matcher(clause.substring(start.start()));
            while (source.find()) {
                boolean isCall = source.group(3) != null;
                if (source.group(2) != null || !isCall) {
                    addTable(tables, source.group(1), source.group(2));
                }
            }
        }
        Matcher target = SQL_TARGET.matcher(text);
        while (target.find()) {
            if (target.group(1) == null) {
                addTable(tables, target.group(2), target.group(3));
            }
        }
    }

    private static void addTable(List<TableReference> tables, String first, String table) {
        if (table != null) {
            tables.add(new TableReference(first.replace("\"", ""), table.replace("\"", "")));
        } else if (!SQL_NOT_A_TABLE.contains(first.toUpperCase(Locale.ROOT))) {
            tables.add(new TableReference(null, first.replace("\"", "")));
        }
    }

    private static List<String> tablesOutsideBilling(String sql) {
        return referencedTables(sql).stream().filter(t -> !"billing".equals(t.schema())).map(Object::toString).toList();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT 1 FROM billing.a x, purchase_orders.lines y",
            "SELECT x.id,\n y.id\nFROM billing.a AS x,\n     purchase_orders.lines AS y\nWHERE x.id = y.id",
            "SELECT 1 FROM billing.a x JOIN billing.b y ON y.id = x.id, purchase_orders.lines l",
            "SELECT 1 FROM billing.a x, LATERAL (SELECT 1, 2 FROM billing.b) y, purchase_orders.lines l",
            "SELECT 1 FROM billing.a x, unnest($1::int[], $2::int[]) u, purchase_orders.lines",
            "SELECT (SELECT count(*) FROM billing.a x, purchase_orders.lines y), 2",
            "SELECT 1 FROM (billing.a x CROSS JOIN purchase_orders.lines y)",
            "DELETE FROM billing.a USING billing.b, purchase_orders.lines l",
            "UPDATE billing.a AS x SET n = 1 FROM billing.b, purchase_orders.lines l",
            "SELECT 1 FROM billing.a, \"purchase_orders\".\"lines\"",
            "SELECT 1 FROM billing.a, -- it's here\n purchase_orders.lines"})
    void sqlScannerReadsEveryTableInAFromList(String sql) {
        assertEquals(List.of("purchase_orders.lines"), tablesOutsideBilling(sql));
    }

    @Test
    void sqlScannerReportsUnqualifiedTables() {
        assertEquals(List.of("lines"), tablesOutsideBilling("SELECT 1 FROM billing.a x, lines y"));
        assertEquals(List.of("lines"), tablesOutsideBilling("INSERT INTO lines (id, n) VALUES (?, ?)"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT x.id, lower(x.m), y.n FROM billing.a x ORDER BY x.id, y.n",
            "SELECT x.id FROM billing.a x JOIN billing.b y ON coalesce(x.m, y.m) = y.m WHERE x.id IN (?, ?) GROUP BY x.id, y.n",
            "SELECT t.id FROM unnest(?::uuid[], ?::int[]) AS t(id, n), billing.a",
            "WITH a AS (SELECT 1 FROM billing.a), b (m, n) AS (SELECT 1, 2 FROM a) SELECT 1 FROM a, b",
            "SELECT EXTRACT(EPOCH FROM x.created_at), x.id FROM billing.a x",
            "UPDATE billing.a SET m = 1, n = 2 WHERE o IS DISTINCT FROM p RETURNING m, n",
            "INSERT INTO billing.a (m, n) SELECT x.m, x.n FROM billing.b x ON CONFLICT (m) DO UPDATE SET n = 1, o = 2",
            "SELECT 'FROM b, c', x.n FROM billing.a x FOR UPDATE OF x SKIP LOCKED"})
    void sqlScannerSkipsCommasOutsideAFromList(String sql) {
        assertEquals(List.of(), tablesOutsideBilling(sql));
    }

    /** Counts the table references in the SQL and adds each one outside the owned schema to the violations. */
    private static int verifySqlFragment(String sqlText, String ownedSchema, Path sourceFile, Set<String> violations) {
        int count = 0;
        for (TableReference table : referencedTables(sqlText)) {
            if (table.schema() == null) {
                violations.add("Unqualified SQL table '" + table + "' in " + sourceFile
                        + ": must prefix with '" + ownedSchema + ".'");
            } else if (!table.schema().equalsIgnoreCase(ownedSchema)) {
                violations.add("Cross-schema SQL violation in " + sourceFile + ": referenced '"
                        + table + "', but module owns '" + ownedSchema + "'.");
            }
            count++;
        }
        return count;
    }

    /** SQL, or a piece of it that names a table of any module. */
    private static boolean looksLikeSqlFragment(String s, Collection<String> schemas) {
        return Pattern.compile("(?i)\\b(?:(?:SELECT|INSERT\\s+INTO|MERGE\\s+INTO|UPDATE|DELETE\\s+FROM|TRUNCATE"
                        + "|CREATE\\s+(?:TABLE|(?:UNIQUE\\s+)?INDEX))\\s|(?:FROM|JOIN|USING|INTO|UPDATE)\\s+\"?(?:"
                        + String.join("|", schemas) + ")\"?\\s*\\.)")
                .matcher(s)
                .find();
    }

    // The rules above prove nothing about a module they never look at. These trees hold modules no test names. The
    // ArchUnit rules run on compiled classes, so here only their module list (discoverModules) is proven.

    private static void writeModule(Path modulesDir, String module, String schema, String sql) throws IOException {
        for (String part : MODULE_PARTS) {
            write(modulesDir.resolve(module).resolve(part).resolve("package-info.java"), "");
        }
        write(modulesDir.resolve(module).resolve("Module.java"), "final class Module {}\n");
        write(modulesDir.resolve(module).resolve("database").resolve("Db.java"), "final class Db {\n"
                + "    public static final String SCHEMA = \"" + schema + "\";\n"
                + "    String query = \"" + sql + "\";\n}\n");
    }

    private static void write(Path file, String source) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, source);
    }

    @Test
    void unregisteredCleanModulePasses(@TempDir Path modulesDir) throws IOException {
        writeModule(modulesDir, "purchaseorders", "purchase_orders", "SELECT id FROM purchase_orders.lines");
        writeModule(modulesDir, "billing", "billing", "SELECT id FROM billing.invoices");

        Map<String, String> modules = discoverModules(modulesDir);

        assertEquals(Map.of("billing", "billing", "purchaseorders", "purchase_orders"), modules);
        for (String module : modules.keySet()) {
            assertEquals(List.of(), layoutViolations(modulesDir.resolve(module)));
            assertEquals(new SqlScan(1, Set.of()), scanSql(modulesDir.resolve(module), module, modules));
        }
    }

    @Test
    void unregisteredModuleIsCaughtJoiningAnotherSchema(@TempDir Path modulesDir) throws IOException {
        writeModule(modulesDir, "purchaseorders", "purchase_orders", "SELECT id FROM purchase_orders.lines");
        writeModule(modulesDir, "billing", "billing",
                "SELECT i.id FROM billing.invoices i JOIN purchase_orders.lines l ON l.id = i.line_id");

        Set<String> violations = scanSql(modulesDir.resolve("billing"), "billing", discoverModules(modulesDir)).violations();

        assertEquals(1, violations.size(), violations.toString());
        assertTrue(violations.iterator().next().contains("referenced 'purchase_orders.lines'"), violations.toString());
    }

    @Test
    void moduleWithoutSqlOrUseCasesPasses(@TempDir Path modulesDir) throws IOException {
        writeModule(modulesDir, "billing", "billing", "");
        Files.delete(modulesDir.resolve("billing").resolve("features").resolve("package-info.java"));

        assertEquals(List.of(), layoutViolations(modulesDir.resolve("billing")));
        assertEquals(new SqlScan(0, Set.of()), scanSql(modulesDir.resolve("billing"), "billing", discoverModules(modulesDir)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "import io.modularmonolith.modules.purchaseorders.database.Db;",
            "import io.modularmonolith.modules.purchaseorders.domain.*;",
            "import static io.modularmonolith.modules.purchaseorders.database.Db.SCHEMA;",
            "import io.modularmonolith.modules.purchaseorders.Module;",
            "class X { String s = io.modularmonolith.modules\n    .purchaseorders.database.Db.SCHEMA; }",
            "class X { Class<?> c = Class.forName(\"io.modularmonolith.modules.purchaseorders.domain.Order\"); }"})
    void sourceNamingAnotherModulesInternalsIsReported(String source, @TempDir Path modulesDir) throws IOException {
        writeModule(modulesDir, "purchaseorders", "purchase_orders", "");
        writeModule(modulesDir, "billing", "billing", "");
        write(modulesDir.resolve("billing").resolve("features").resolve("X.java"), source);

        Set<String> violations =
                foreignModulePaths(modulesDir.resolve("billing"), "billing", discoverModules(modulesDir).keySet());

        assertEquals(1, violations.size(), violations.toString());
        assertTrue(violations.iterator().next().contains("uses io.modularmonolith.modules.purchaseorders."));
    }

    @Test
    void sourceNamingContractsOrOwnTypesPasses(@TempDir Path modulesDir) throws IOException {
        writeModule(modulesDir, "purchaseorders", "purchase_orders", "");
        writeModule(modulesDir, "billing", "billing", "");
        write(modulesDir.resolve("billing").resolve("features").resolve("X.java"), """
                package io.modularmonolith.modules.billing.features;
                import io.modularmonolith.modules.billing.domain.Invoice;
                import io.modularmonolith.modules.purchaseorders.contracts.PurchaseOrderPlaced;
                // import io.modularmonolith.modules.purchaseorders.domain.PurchaseOrder;
                """);

        assertEquals(Set.of(),
                foreignModulePaths(modulesDir.resolve("billing"), "billing", discoverModules(modulesDir).keySet()));
    }

    @Test
    void discoveryNeverSkipsAModuleItCannotCheck(@TempDir Path modulesDir) throws IOException {
        assertDiscoveryFails(modulesDir, "No modules found");

        write(modulesDir.resolve("billing").resolve("BillingModule.java"), "final class BillingModule {}\n");
        assertDiscoveryFails(modulesDir, "by adding 'public static final String SCHEMA");
        assertEquals(MODULE_PARTS.size(), layoutViolations(modulesDir.resolve("billing")).size());

        writeModule(modulesDir, "billing", "purchase_orders", "");
        writeModule(modulesDir, "purchaseorders", "purchase_orders", "");
        assertDiscoveryFails(modulesDir, "which another module already owns");

        write(modulesDir.resolve("Billing.java"), "final class Billing {}\n");
        assertDiscoveryFails(modulesDir, "outside every module");
    }

    private static void assertDiscoveryFails(Path modulesDir, String message) {
        AssertionError error = assertThrows(AssertionError.class, () -> discoverModules(modulesDir));
        assertTrue(error.getMessage().contains(message), error.getMessage());
    }
}
