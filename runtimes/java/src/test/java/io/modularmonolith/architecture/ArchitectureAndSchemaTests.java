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

    private static final Pattern STRING_LITERAL_PATTERN =
            Pattern.compile("\"(?:\\\\.|[^\"\\\\\\r\\n])*\"");

    private static final Pattern TEXT_BLOCK_PATTERN =
            Pattern.compile("\"\"\"[ \\t\\f]*\\R(.*?)\"\"\"", Pattern.DOTALL);

    /**
     * Tables the host (composition root) may name in SQL: catalog views for the startup and readiness checks, and
     * the module outboxes it waits on after seeding. Anything else in {@code api/} fails the scan.
     */
    private static final Set<String> HOST_SQL_TABLES = Set.of(
            "information_schema.tables",
            "information_schema.schemata",
            "users.outbox_messages",
            "catalog.outbox_messages");

    // JOIN LATERAL (subquery) names no table, as in the Rust guardrail; the subquery's own FROM is still scanned.
    private static final Pattern SQL_TABLE_CLAUSE_PATTERN = Pattern.compile(
            "(?i)\\b(?:FROM|JOIN|INTO|(?<!FOR\\s)(?<!DO\\s)UPDATE)\\s+(?!LATERAL\\s*\\()(?:(?<schema>[a-zA-Z_][a-zA-Z0-9_]*)\\.)?(?<table>[a-zA-Z_][a-zA-Z0-9_]*)\\b");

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

    @ParameterizedTest
    @MethodSource("moduleNames")
    void moduleHasOnlyRootContractsDomainFeaturesAndDatabasePackages(String module) throws IOException {
        assertEquals(List.of(), layoutViolations(MODULES_DIR.resolve(module)));
    }

    private static List<String> layoutViolations(Path moduleDir) throws IOException {
        List<String> violations = new ArrayList<>();
        if (list(moduleDir).stream().noneMatch(p -> p.toString().endsWith(".java"))) {
            violations.add("Module root class is missing: add a <Module>Module.java to " + moduleDir);
        }
        for (String part : MODULE_PARTS) {
            if (list(moduleDir.resolve(part)).isEmpty()) {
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
        try (Stream<Path> files = Files.walk(moduleDir)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java") && !p.startsWith(databaseDir)).toList()) {
                for (String literal : stringLiterals(Files.readString(file))) {
                    assertFalse(
                            looksLikeSqlFragment(literal, schemas) && SQL_TABLE_CLAUSE_PATTERN.matcher(literal).find(),
                            "SQL found in " + file + ". Move it to the module's database package.");
                }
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
        SqlScan scan = scanSql(MODULES_DIR.resolve(module), module, discoverModules(MODULES_DIR));
        assertEquals(Set.of(), scan.violations());
        assertTrue(scan.tableReferences() > 0,
                "Found no SQL in module " + module + ": its queries and locks belong in its database package.");
    }

    private record SqlScan(int tableReferences, Set<String> violations) {
    }

    private static SqlScan scanSql(Path moduleDir, String module, Map<String, String> modules) throws IOException {
        String ownedSchema = modules.get(module);
        Set<String> violations = new LinkedHashSet<>();
        int tableReferences = 0;
        try (Stream<Path> files = Files.walk(moduleDir)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                StringBuilder combinedLiterals = new StringBuilder();
                for (String unquoted : stringLiterals(Files.readString(file))) {
                    combinedLiterals.append(' ').append(unquoted);
                    if (looksLikeSqlFragment(unquoted, modules.values())) {
                        tableReferences += verifySqlFragment(unquoted, ownedSchema, file, violations);
                    }
                }

                // Also verify concatenated multiline SQL statements inside each file
                if (looksLikeSqlFragment(combinedLiterals.toString(), modules.values())) {
                    verifySqlFragment(combinedLiterals.toString(), ownedSchema, file, violations);
                }
            }
        }
        return new SqlScan(tableReferences, violations);
    }

    @Test
    void hostSqlIsSchemaQualifiedAndOnlyNamesAllowListedTables() throws IOException {
        Path hostDir = Path.of("src", "main", "java", "io", "modularmonolith", "api");
        Collection<String> schemas = discoverModules(MODULES_DIR).values();
        Set<String> found = new TreeSet<>();
        try (Stream<Path> files = Files.walk(hostDir)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                for (String literal : stringLiterals(Files.readString(file))) {
                    if (!looksLikeSqlFragment(literal, schemas)) {
                        continue;
                    }
                    Matcher m = SQL_TABLE_CLAUSE_PATTERN.matcher(literal);
                    while (m.find()) {
                        String schema = m.group("schema");
                        String table = m.group("table");
                        assertFalse(schema == null || schema.isBlank(),
                                "Unqualified SQL table '" + table + "' in " + file + ".");
                        String reference = (schema + "." + table).toLowerCase(Locale.ROOT);
                        assertTrue(HOST_SQL_TABLES.contains(reference),
                                "Host SQL in " + file + " names '" + reference + "'. Move it into the owning module, "
                                        + "or add it to HOST_SQL_TABLES if the host really must read it.");
                        found.add(reference);
                    }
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
        List<String> literals = stringLiterals(source);
        assertEquals(2, literals.size(), literals.toString());
        assertTrue(literals.get(0).contains("FROM public.leak"), literals.toString());
        assertEquals("SELECT 1 FROM orders.orders", literals.get(1));
        Matcher m = SQL_TABLE_CLAUSE_PATTERN.matcher(literals.get(0));
        assertTrue(m.find());
        assertEquals("public", m.group("schema"));
    }

    /** The contents of every string literal in a source file: {@code """} text blocks, then ordinary literals. */
    private static List<String> stringLiterals(String source) {
        List<String> literals = new ArrayList<>();
        Matcher blocks = TEXT_BLOCK_PATTERN.matcher(source);
        StringBuilder rest = new StringBuilder();
        while (blocks.find()) {
            literals.add(blocks.group(1));
            blocks.appendReplacement(rest, " ");
        }
        blocks.appendTail(rest);
        Matcher plain = STRING_LITERAL_PATTERN.matcher(rest);
        while (plain.find()) {
            String raw = plain.group();
            literals.add(raw.substring(1, raw.length() - 1));
        }
        return literals;
    }

    /** Counts the table references in the SQL and adds each one outside the owned schema to the violations. */
    private static int verifySqlFragment(String sqlText, String ownedSchema, Path sourceFile, Set<String> violations) {
        int count = 0;
        Matcher m = SQL_TABLE_CLAUSE_PATTERN.matcher(sqlText);
        while (m.find()) {
            String schema = m.group("schema");
            String table = m.group("table");
            if (schema == null) {
                violations.add("Unqualified SQL table '" + table + "' in " + sourceFile
                        + ": must prefix with '" + ownedSchema + ".'");
            } else if (!schema.toLowerCase(Locale.ROOT).equals(ownedSchema)) {
                violations.add("Cross-schema SQL violation in " + sourceFile + ": referenced '"
                        + schema + "." + table + "', but module owns '" + ownedSchema + "'.");
            }
            count++;
        }
        return count;
    }

    private static boolean looksLikeSqlFragment(String s, Collection<String> schemas) {
        String upper = s.toUpperCase(Locale.ROOT);
        return upper.contains("SELECT ")
                || upper.contains("INSERT INTO ")
                || upper.contains("UPDATE ")
                || upper.contains("DELETE FROM ")
                || upper.contains("CREATE TABLE ")
                || upper.contains("CREATE INDEX ")
                || upper.contains("CREATE UNIQUE INDEX ")
                || schemas.stream().anyMatch(schema -> upper.contains("FROM " + schema.toUpperCase(Locale.ROOT) + "."));
    }

    // The rules above prove nothing about a module they never look at. These trees hold modules no test names. The
    // import rules run on compiled classes, so here only their module list (discoverModules) is proven.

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
