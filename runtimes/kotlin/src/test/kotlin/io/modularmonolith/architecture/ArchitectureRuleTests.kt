package io.modularmonolith.architecture

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Every rule of [Rules] finds its violation in a small sample tree, so none can pass by scanning nothing. */
class ArchitectureRuleTests {
    @TempDir
    lateinit var root: Path

    private val project get() = Project(root)

    private fun write(path: String, content: String) {
        root.resolve(path).apply { parent.createDirectories() }.writeText(content)
    }

    private fun source(path: String, body: String) {
        val packageName = "io.modularmonolith." + path.substringBeforeLast('/', "").replace('/', '.')
        write("src/main/kotlin/io/modularmonolith/$path", "package ${packageName.trimEnd('.')}\n\n$body\n")
    }

    private fun module(name: String, schema: String = name) {
        val type = name.replaceFirstChar(Char::uppercase)
        source("modules/$name/${type}Module.kt", "class ${type}Module(s: Any) : AppModule(\"$type\", \"$schema\", s)")
        source("modules/$name/contracts/${type}Event.kt", "class ${type}Event")
        source("modules/$name/domain/${type}Thing.kt", "class ${type}Thing")
        source("modules/$name/features/Use$type.kt", "class Use$type")
        source("modules/$name/database/${type}Db.kt", "class ${type}Db { val sql = \"SELECT id FROM $schema.things\" }")
        write("src/main/resources/db/$schema.sql", "CREATE SCHEMA IF NOT EXISTS $schema;\nCREATE TABLE $schema.things (id uuid);")
    }

    @BeforeTest
    fun sample() {
        module("billing")
        module("orders")
    }

    private val manifestPath get() = root.resolve("modular-monolith.json")

    private fun manifest(billingDependsOn: String = "") = write(
        "modular-monolith.json",
        """{"modules":[{"name":"billing","schema":"billing","dependsOn":[$billingDependsOn]},
           {"name":"orders","schema":"orders","dependsOn":[]}]}""",
    )

    private val allRules: List<(Project) -> List<String>> = listOf(
        Rules::discovery, Rules::layout, Rules::packagesMatchFolders, Rules::contractsOnlyAcrossModules,
        Rules::hostUsesRootsAndContracts, Rules::commonIsTheSharedKernel, Rules::contractsArePure, Rules::domainIsPure,
        Rules::featuresDoNotReachUpOrIntoDrivers, Rules::databaseDoesNotReachUp,
        Rules::databaseDriversStayInCommonDatabase, Rules::onlyFeaturesDefineEndpoints, Rules::packagesAreAcyclic,
        Rules::interfacesOnlyInContractsAndSeams, Rules::noRepositoryServiceOrUnitOfWork, Rules::noFrameworks,
        Rules::noNotNullAssertions, Rules::commonIsOrganizedByConcern, Rules::moduleSqlNamesOnlyItsSchema,
        Rules::sqlLivesInDatabasePackages, Rules::hostSql, Rules::nothingUsesThePublicSchema, Rules::schemaFiles,
    )

    /** [rule] reports exactly one violation, which contains [expected]. */
    private fun reports(rule: (Project) -> List<String>, expected: String) {
        val violations = rule(project)
        assertEquals(1, violations.size, violations.joinToString("\n").ifEmpty { "no violation" })
        assertContains(violations.single(), expected)
    }

    @Test
    fun `a clean tree passes every rule`() {
        source("modules/billing/features/Uses.kt", "import io.modularmonolith.modules.orders.contracts.OrdersEvent\n" +
            "// import io.modularmonolith.modules.orders.domain.OrdersThing and a!!\n" +
            "/* /* nested */ java.sql.Connection */\n" +
            "class Uses(val event: OrdersEvent, val different: Boolean = event !== event)")
        manifest("\"orders\"")
        assertEquals(emptyList(), allRules.flatMap { it(project) })
        assertEquals(emptyList(), Rules.manifest(project, manifestPath))
        assertEquals(1, Rules.scanSql(project, "billing").tableReferences)
    }

    @Test
    fun `discovery refuses what it cannot check`() {
        write("src/main/kotlin/io/modularmonolith/modules/Loose.kt", "class Loose")
        reports(Rules::discovery, "outside every module")
    }

    @Test
    fun `discovery requires one owned schema per module`() {
        module("shipments", "public")
        reports(Rules::discovery, "never 'public'")
    }

    @Test
    fun `discovery refuses a shared schema and an empty tree`() {
        module("shipments", "billing")
        reports(Rules::discovery, "share schema 'billing'")
        assertContains(Rules.discovery(Project(root.resolve("nothing"))).single(), "No modules found")
    }

    @Test
    fun `layout reports missing and unexpected packages`() {
        source("modules/billing/services/Helper.kt", "class Helper")
        reports(Rules::layout, "Unexpected package services")
        root.resolve("src/main/kotlin/io/modularmonolith/modules/billing/services").toFile().deleteRecursively()
        root.resolve("src/main/kotlin/io/modularmonolith/modules/billing/contracts").toFile().deleteRecursively()
        reports(Rules::layout, "add modules/billing/contracts")
    }

    @Test
    fun `packages that do not match their folder are reported`() {
        write("src/main/kotlin/io/modularmonolith/modules/billing/features/Moved.kt", "package io.modularmonolith.api\n")
        reports(Rules::packagesMatchFolders, "declare 'io.modularmonolith.modules.billing.features'")
    }

    @Test
    fun `another module's internals are reported however they are named`() {
        val references = listOf(
            "import io.modularmonolith.modules.orders.database.OrdersDb",
            "import io.modularmonolith.modules.orders.domain.*",
            "import io.modularmonolith.modules.orders.OrdersModule as Other",
            "val x = io.modularmonolith.modules\n    .orders.database.OrdersDb()",
            "val x = Class.forName(\"io.modularmonolith.modules.orders.domain.OrdersThing\")",
            "val x = \"\${io.modularmonolith.modules.orders.features.UseOrders()}\"",
            "val x = io.modularmonolith.modules.`orders`.database.OrdersDb()",
        )
        for (reference in references) {
            source("modules/billing/features/Leak.kt", reference)
            reports(Rules::contractsOnlyAcrossModules, "use only io.modularmonolith.modules.orders.contracts")
        }
    }

    @Test
    fun `the host may not use module internals`() {
        source("api/Host.kt", "val x = io.modularmonolith.modules.billing.database.BillingDb()")
        reports(Rules::hostUsesRootsAndContracts, "use the module root or its contracts")
    }

    @Test
    fun `common may not know a module`() {
        source("common/web/Leak.kt", "import io.modularmonolith.modules.billing.contracts.BillingEvent")
        reports(Rules::commonIsTheSharedKernel, "common knows no module")
    }

    @Test
    fun `contracts may not use internals`() {
        source("modules/billing/contracts/Leak.kt", "import io.modularmonolith.modules.billing.domain.BillingThing")
        reports(Rules::contractsArePure, "contracts hold events and interfaces only")
    }

    @Test
    fun `the domain may not use infrastructure or the module root`() {
        for (import in listOf(
            "java.sql.Connection", "io.ktor.http.HttpStatusCode", "io.modularmonolith.common.database.Database",
            "io.modularmonolith.modules.billing.features.UseBilling", "io.modularmonolith.modules.billing.BillingModule",
        )) {
            source("modules/billing/domain/Leak.kt", "import $import")
            reports(Rules::domainIsPure, "the domain knows no HTTP")
        }
    }

    @Test
    fun `features may not use drivers, the root or the host`() {
        for (import in listOf("org.postgresql.util.PSQLException", "io.modularmonolith.api.ApiHost")) {
            source("modules/billing/features/Leak.kt", "import $import")
            reports(Rules::featuresDoNotReachUpOrIntoDrivers, "module's database class")
        }
        source("modules/billing/features/Leak.kt", "val c: java.sql.Connection? = null")
        reports(Rules::featuresDoNotReachUpOrIntoDrivers, "java.sql.Connection")
        reports(Rules::databaseDriversStayInCommonDatabase, "go through common.database.Database")
    }

    @Test
    fun `database code may not use features or HTTP`() {
        for (import in listOf("io.modularmonolith.modules.billing.features.UseBilling", "io.modularmonolith.common.web.Reply")) {
            source("modules/billing/database/Leak.kt", "import $import")
            reports(Rules::databaseDoesNotReachUp, "move HTTP and use-case logic to features")
        }
    }

    @Test
    fun `endpoints belong to features`() {
        source("modules/billing/domain/Leak.kt", "fun map(routes: Any) = routes.get(\"/api/billing\", null)")
        reports(Rules::onlyFeaturesDefineEndpoints, "maps a route")
        source("modules/billing/domain/Leak.kt", "import io.modularmonolith.common.web.Reply")
        reports(Rules::onlyFeaturesDefineEndpoints, "define endpoints in the module's features package")
    }

    @Test
    fun `package cycles are reported`() {
        source("common/web/Web.kt", "import io.modularmonolith.common.auth.Auth\nclass Web")
        source("common/auth/Auth.kt", "val web: io.modularmonolith.common.web.Web? = null\nclass Auth")
        reports(Rules::packagesAreAcyclic, "Package cycle io.modularmonolith.common.auth -> ")
    }

    @Test
    fun `the manifest is compared with the modules, schemas and dependencies`() {
        manifest()
        source("modules/billing/features/Uses.kt", "import io.modularmonolith.modules.orders.contracts.OrdersEvent")
        reports({ Rules.manifest(it, manifestPath) }, "uses 'orders' without declaring it")
        module("shipments")
        assertContains(Rules.manifest(project, manifestPath).first(), "declare every module in both")
        write("modular-monolith.json", """{"modules":[{"name":"billing","schema":"money","dependsOn":["orders"]},
            {"name":"orders","schema":"orders","dependsOn":[]},{"name":"shipments","schema":"shipments","dependsOn":[]}]}""")
        reports({ Rules.manifest(it, manifestPath) }, "modular-monolith.json says 'money'")
    }

    @Test
    fun `interfaces outside contracts and seams are reported`() {
        source("modules/billing/contracts/Api.kt", "interface Api")
        source("modules/billing/domain/State.kt", "sealed interface State")
        source("modules/billing/features/Port.kt", "class Holder {\n    interface Port\n}")
        reports(Rules::interfacesOnlyInContractsAndSeams, "Port: use a concrete class")
    }

    @Test
    fun `repositories and services are reported`() {
        source("modules/billing/database/Repo.kt", "class BillingRepository")
        reports(Rules::noRepositoryServiceOrUnitOfWork, "BillingRepository")
        source("modules/billing/database/Repo.kt", "object BillingService")
        reports(Rules::noRepositoryServiceOrUnitOfWork, "BillingService")
    }

    @Test
    fun `frameworks and not-null assertions are reported`() {
        source("api/Host.kt", "import org.koin.core.context.startKoin")
        reports(Rules::noFrameworks, "plain classes and plain SQL")
        for (body in listOf("fun f(x: Int?) = x!!", "fun f(x: Int?) = \"value \${x!!}\"")) {
            source("api/Host.kt", body)
            reports(Rules::noNotNullAssertions, "uses !!")
        }
    }

    @Test
    fun `an unknown package in common is reported`() {
        source("common/helpers/Helper.kt", "class Helper")
        reports(Rules::commonIsOrganizedByConcern, "common.helpers")
    }

    @Test
    fun `module SQL outside its schema is reported in every kind of literal`() {
        val statements = mapOf(
            "\"SELECT id FROM orders.things\"" to "Cross-schema SQL",
            "\"\"\"\n    SELECT b.id FROM billing.things b\n    JOIN orders.things o ON o.id = b.id\n\"\"\"" to "'orders.things'",
            "\"SELECT id FROM things\"" to "write 'billing.things'",
            "\"SELECT id FROM public.things\"" to "'public.things'",
            "\"SELECT id \" + \"FROM \" + \"orders.things\"" to "'orders.things'",
            "buildString { append(\"SELECT 1 \"); append(\"FROM orders.things\") }" to "'orders.things'",
            "\"SELECT id FROM \$table\"" to "takes a table name from a template",
            "\"SELECT id FROM \${schema}.things\"" to "takes a table name from a template",
            "\"SELECT \$columns FROM orders.things WHERE \${a.b { 1 }}\"" to "'orders.things'",
        )
        for ((statement, expected) in statements) {
            source("modules/billing/database/Leak.kt", "val sql = $statement")
            val violations = Rules.moduleSqlNamesOnlyItsSchema(project)
            assertTrue(violations.any { expected in it }, "$statement gave $violations")
        }
    }

    @Test
    fun `constants in SQL templates are read`() {
        source(
            "modules/billing/database/Leak.kt",
            "const val JOINED = \"JOIN orders.things o ON true\"\nval sql = \"SELECT 1 FROM billing.things b \$JOINED\"",
        )
        assertTrue(Rules.moduleSqlNamesOnlyItsSchema(project).all { "orders.things" in it })
        assertTrue(Rules.moduleSqlNamesOnlyItsSchema(project).isNotEmpty())
    }

    @Test
    fun `SQL outside the database package is reported`() {
        source("modules/billing/features/Leak.kt", "val sql = \"DELETE FROM billing.things\"")
        reports(Rules::sqlLivesInDatabasePackages, "move it to modules/billing/database")
    }

    @Test
    fun `host SQL outside the allow list is reported`() {
        source("api/Host.kt", "val sql = \"SELECT 1 FROM billing.things\"")
        reports(Rules::hostSql, "move it into the owning module")
    }

    @Test
    fun `the public schema is reported in code and in migrations`() {
        source("common/database/Leak.kt", "val sql = \"SELECT 1 FROM public.things\"")
        reports(Rules::nothingUsesThePublicSchema, "Leak.kt names the public schema")
        source("common/database/Leak.kt", "val fine = 1")
        write("src/main/resources/db/billing/0002_leak.sql", "CREATE TABLE public.notes (id uuid);")
        reports(Rules::nothingUsesThePublicSchema, "0002_leak.sql")
    }

    @Test
    fun `migrations stay in their own schema`() {
        val statements = mapOf(
            "ALTER TABLE accounts ADD COLUMN note text;" to "'accounts'",
            "ALTER TABLE IF EXISTS ONLY orders.things DROP COLUMN note;" to "'orders.things'",
            "CREATE TABLE billing.notes (id uuid REFERENCES orders.things (id));" to "'orders.things'",
            "CREATE INDEX ix_note ON accounts (note);" to "'accounts'",
            "DROP INDEX IF EXISTS ix_note;" to "'ix_note'",
            "UPDATE billing.things t SET id = o.id FROM orders.things o;" to "'orders.things'",
            "DELETE FROM accounts;" to "'accounts'",
            "TRUNCATE orders.things;" to "'orders.things'",
            "CREATE TYPE mood AS ENUM ('a');" to "'mood'",
            "DROP SCHEMA IF EXISTS orders CASCADE;" to "changes schema 'orders'",
        )
        for ((sql, expected) in statements) {
            write("src/main/resources/db/billing/0002_change.sql", sql)
            reports(Rules::schemaFiles, expected)
        }
        write(
            "src/main/resources/db/billing/0002_change.sql",
            """
            -- copied from the old notes table
            ALTER TABLE billing.things ADD COLUMN note text NOT NULL DEFAULT 'moved from orders';
            ALTER TABLE "billing"."things" ADD CONSTRAINT fk FOREIGN KEY (note) REFERENCES billing.roles(name)
                ON UPDATE CASCADE;
            CREATE UNIQUE INDEX IF NOT EXISTS ix_note ON billing.things (note) WHERE note IS DISTINCT FROM id;
            WITH recent AS (SELECT id FROM billing.things) UPDATE billing.things SET note = '' FROM recent;
            """,
        )
        assertEquals(emptyList(), Rules.schemaFiles(project))
    }

    @Test
    fun `each module has one baseline and no stray files`() {
        for (path in listOf("accounts.sql", "billing/0001_again.sql", "billing/notes.txt", "billing/old/0002_x.sql")) {
            write("src/main/resources/db/$path", "CREATE TABLE billing.x (id uuid);")
            reports(Rules::schemaFiles, "is never applied")
            root.resolve("src/main/resources/db/$path").toFile().delete()
        }
        root.resolve("src/main/resources/db/billing.sql").toFile().delete()
        reports(Rules::schemaFiles, "db/billing.sql is missing")
    }

    @Test
    fun `the lexer separates comments, literals and templates`() {
        val text = KotlinText.of(
            "// \"SELECT 1 FROM public.comment\"\nval q = '\"'\nval a = \"SELECT id\\nFROM \" + \"orders\" + suffix(\"x\") + \" o\"\n" +
                "val b = \"\"\"say \"hi\" \${ if (x) \"}\" else 2 }\"\"\"\"\n",
        )
        assertEquals("[orders]", Sql.referencedTables(text.statements().first()).toString())
        assertContains(text.literals, "}")
        assertTrue(text.literals.any { it.startsWith("say \"hi\"") && it.endsWith("\"") }, text.literals.toString())
        assertTrue(text.code.none { it == '/' })
    }

    @Test
    fun `the SQL scanner reads every table of a FROM list and nothing else`() {
        fun outside(sql: String) = Sql.referencedTables(sql).filter { it.schema != "billing" }.map { it.toString() }
        for (sql in listOf(
            "SELECT 1 FROM billing.a x, purchase_orders.lines y",
            "SELECT 1 FROM billing.a x JOIN billing.b y ON y.id = x.id, purchase_orders.lines l",
            "SELECT 1 FROM billing.a x, LATERAL (SELECT 1, 2 FROM billing.b) y, purchase_orders.lines l",
            "SELECT 1 FROM billing.a x, unnest(\$1::int[], \$2::int[]) u, purchase_orders.lines",
            "SELECT (SELECT count(*) FROM billing.a x, purchase_orders.lines y), 2",
            "SELECT 1 FROM (billing.a x CROSS JOIN purchase_orders.lines y)",
            "DELETE FROM billing.a USING billing.b, purchase_orders.lines l",
            "UPDATE billing.a AS x SET n = 1 FROM billing.b, purchase_orders.lines l",
            "SELECT 1 FROM billing.a, \"purchase_orders\".\"lines\"",
            "SELECT 1 FROM billing.a, -- it's here\n purchase_orders.lines",
        )) {
            assertEquals(listOf("purchase_orders.lines"), outside(sql), sql)
        }
        assertEquals(listOf("lines"), outside("INSERT INTO lines (id, n) VALUES (?, ?)"))
        for (sql in listOf(
            "SELECT x.id, lower(x.m), y.n FROM billing.a x ORDER BY x.id, y.n",
            "SELECT t.id FROM unnest(?::uuid[], ?::int[]) AS t(id, n), billing.a",
            "WITH a AS (SELECT 1 FROM billing.a), b (m, n) AS (SELECT 1, 2 FROM a) SELECT 1 FROM a, b",
            "SELECT EXTRACT(EPOCH FROM x.created_at), x.id FROM billing.a x",
            "UPDATE billing.a SET m = 1, n = 2 WHERE o IS DISTINCT FROM p RETURNING m, n",
            "INSERT INTO billing.a (m, n) SELECT x.m, x.n FROM billing.b x ON CONFLICT (m) DO UPDATE SET n = 1, o = 2",
            "SELECT 'FROM b, c', x.n FROM billing.a x FOR UPDATE OF x SKIP LOCKED",
        )) {
            assertEquals(emptyList(), outside(sql), sql)
        }
    }
}
