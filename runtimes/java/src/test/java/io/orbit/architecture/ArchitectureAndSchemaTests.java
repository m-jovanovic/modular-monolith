package io.orbit.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.library.dependencies.SlicesRuleDefinition;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ArchitectureAndSchemaTests {
    private static final Map<String, String> MODULE_SCHEMAS = Map.of(
            "users", "users",
            "catalog", "catalog",
            "inventory", "inventory",
            "orders", "orders",
            "shipments", "shipments");

    private static final Pattern STRING_LITERAL_PATTERN =
            Pattern.compile("\"(?:\\\\.|[^\"\\\\\\r\\n])*\"");

    private static final Pattern SQL_TABLE_CLAUSE_PATTERN = Pattern.compile(
            "(?i)\\b(?:FROM|JOIN|INTO|(?<!FOR\\s)(?<!DO\\s)UPDATE)\\s+(?:(?<schema>[a-zA-Z_][a-zA-Z0-9_]*)\\.)?(?<table>[a-zA-Z_][a-zA-Z0-9_]*)\\b");

    private static JavaClasses importedClasses;

    @BeforeAll
    static void importProductionClasses() {
        importedClasses = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("io.orbit");
        assertFalse(importedClasses.isEmpty(), "Expected io.orbit production classes to be imported.");
    }

    @ParameterizedTest
    @ValueSource(strings = {"users", "catalog", "inventory", "orders", "shipments"})
    void moduleShouldNeverDependOnAnotherModulesInternalLayers(String module) {
        List<String> forbidden = new ArrayList<>();
        for (String other : MODULE_SCHEMAS.keySet()) {
            if (other.equals(module)) {
                continue;
            }
            forbidden.add("io.orbit.modules." + other + ".domain..");
            forbidden.add("io.orbit.modules." + other + ".application..");
            forbidden.add("io.orbit.modules." + other + ".presentation..");
            forbidden.add("io.orbit.modules." + other + ".infrastructure..");
        }

        if (forbidden.isEmpty()) {
            return;
        }

        noClasses()
                .that().resideInAPackage("io.orbit.modules." + module + "..")
                .should().dependOnClassesThat().resideInAnyPackage(forbidden.toArray(String[]::new))
                .check(importedClasses);
    }

    @Test
    void contractSeamsShouldNeverDependOnInternalModuleLayers() {
        noClasses()
                .that().resideInAnyPackage(
                        "io.orbit.modules..integrationevents..",
                        "io.orbit.modules.catalog.publicapi..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "io.orbit.modules..domain..",
                        "io.orbit.modules..application..",
                        "io.orbit.modules..presentation..",
                        "io.orbit.modules..infrastructure..")
                .check(importedClasses);
    }

    @Test
    void domainLayerShouldBePureJavaWithZeroFrameworkOrSqlDependencies() {
        noClasses()
                .that().resideInAnyPackage("io.orbit.common.domain..", "io.orbit.modules..domain..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "io.orbit.common.application..",
                        "io.orbit.common.eventbus..",
                        "io.orbit.common.presentation..",
                        "io.orbit.common.infrastructure..",
                        "io.orbit.modules..application..",
                        "io.orbit.modules..presentation..",
                        "io.orbit.modules..infrastructure..",
                        "io.orbit.modules..integrationevents..",
                        "io.orbit.modules.catalog.publicapi..",
                        "org.springframework..",
                        "jakarta..",
                        "java.sql..",
                        "javax.sql..")
                .check(importedClasses);
    }

    @Test
    void applicationLayerShouldNotDependOnPresentationInfrastructureWebOrSql() {
        noClasses()
                .that().resideInAnyPackage("io.orbit.common.application..", "io.orbit.modules..application..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "io.orbit.common.presentation..",
                        "io.orbit.common.infrastructure..",
                        "io.orbit.common.eventbus..",
                        "io.orbit.modules..presentation..",
                        "io.orbit.modules..infrastructure..",
                        "org.springframework.web..",
                        "org.springframework.jdbc..",
                        "jakarta.servlet..",
                        "java.sql..",
                        "javax.sql..")
                .check(importedClasses);
    }

    @Test
    void presentationLayerShouldNotDependOnInfrastructureOrSql() {
        noClasses()
                .that().resideInAnyPackage("io.orbit.common.presentation..", "io.orbit.modules..presentation..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "io.orbit.common.infrastructure..",
                        "io.orbit.common.eventbus..",
                        "io.orbit.modules..infrastructure..",
                        "org.springframework.jdbc..",
                        "java.sql..",
                        "javax.sql..")
                .check(importedClasses);
    }

    @ParameterizedTest
    @ValueSource(strings = {"users", "catalog", "inventory", "orders", "shipments"})
    void onlyApiCompositionRootMayDependOnModuleInfrastructure(String module) {
        String infraPkg = "io.orbit.modules." + module + ".infrastructure..";
        noClasses()
                .that().resideOutsideOfPackages("io.orbit.api..", infraPkg)
                .should().dependOnClassesThat().resideInAPackage(infraPkg)
                .check(importedClasses);
    }

    @Test
    void allOrbitPackagesShouldBeStrictlyFreeOfCycles() {
        SlicesRuleDefinition.slices()
                .matching("io.orbit.(**)")
                .should().beFreeOfCycles()
                .check(importedClasses);
    }

    @ParameterizedTest
    @ValueSource(strings = {"users", "catalog", "inventory", "orders", "shipments"})
    void moduleSqlStatementsMustExplicitlyPrefixOwnedSchemaAndNeverTouchPublicOrOtherSchemas(String module)
            throws IOException {
        String expectedSchema = MODULE_SCHEMAS.get(module);
        Path moduleDir = Path.of("src", "main", "java", "io", "orbit", "modules", module);
        assertTrue(Files.isDirectory(moduleDir), "Missing module directory: " + moduleDir);

        int verifiedTableRefs = 0;
        try (Stream<Path> files = Files.walk(moduleDir)) {
            List<Path> javaFiles = files.filter(p -> p.toString().endsWith(".java")).toList();
            assertFalse(javaFiles.isEmpty(), "Expected Java source files in " + moduleDir);

            for (Path file : javaFiles) {
                String content = Files.readString(file);
                Matcher litMatcher = STRING_LITERAL_PATTERN.matcher(content);
                StringBuilder combinedLiterals = new StringBuilder();
                while (litMatcher.find()) {
                    String rawLiteral = litMatcher.group();
                    String unquoted = rawLiteral.substring(1, rawLiteral.length() - 1);
                    combinedLiterals.append(' ').append(unquoted);

                    if (!looksLikeSqlFragment(unquoted)) {
                        continue;
                    }
                    verifiedTableRefs += verifySqlFragment(unquoted, expectedSchema, file);
                }

                // Also verify concatenated multiline SQL statements inside each file
                if (looksLikeSqlFragment(combinedLiterals.toString())) {
                    verifySqlFragment(combinedLiterals.toString(), expectedSchema, file);
                }
            }
        }
        assertTrue(verifiedTableRefs > 0, "Expected at least one SQL table reference in module " + module);
    }

    private static int verifySqlFragment(String sqlText, String expectedSchema, Path sourceFile) {
        int count = 0;
        Matcher m = SQL_TABLE_CLAUSE_PATTERN.matcher(sqlText);
        while (m.find()) {
            String schema = m.group("schema");
            String table = m.group("table");
            assertFalse(
                    schema == null || schema.isBlank(),
                    "Unqualified SQL table '" + table + "' in " + sourceFile
                            + " — must prefix with '" + expectedSchema + ".'");
            assertFalse(
                    "public".equalsIgnoreCase(schema),
                    "Forbidden 'public." + table + "' reference in " + sourceFile);
            assertEquals(
                    expectedSchema,
                    schema.toLowerCase(Locale.ROOT),
                    "Cross-schema SQL violation in " + sourceFile + ": referenced '"
                            + schema + "." + table + "', but module owns '" + expectedSchema + "'.");
            count++;
        }
        return count;
    }

    private static boolean looksLikeSqlFragment(String s) {
        String upper = s.toUpperCase(Locale.ROOT);
        return upper.contains("SELECT ")
                || upper.contains("INSERT INTO ")
                || upper.contains("UPDATE ")
                || upper.contains("DELETE FROM ")
                || upper.contains("CREATE TABLE ")
                || upper.contains("CREATE INDEX ")
                || upper.contains("CREATE UNIQUE INDEX ")
                || upper.contains("FROM " + "USERS.")
                || upper.contains("FROM " + "CATALOG.")
                || upper.contains("FROM " + "INVENTORY.")
                || upper.contains("FROM " + "ORDERS.")
                || upper.contains("FROM " + "SHIPMENTS.");
    }
}
