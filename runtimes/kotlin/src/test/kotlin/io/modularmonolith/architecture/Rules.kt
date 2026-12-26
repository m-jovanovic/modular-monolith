package io.modularmonolith.architecture

import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.container.KoScope
import com.lemonappdev.konsist.api.ext.list.modifierprovider.withoutSealedModifier
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.readText

/** Every architecture rule. Each returns its violations, and every violation says how to fix it. */
object Rules {
    private val PARTS = listOf("contracts", "domain", "features", "database")

    private val COMMON_CONCERNS =
        setOf("auth", "database", "domain", "eventbus", "inbox", "json", "modules", "outbox", "telemetry", "web")

    /** Interfaces of the shared kernel that have several implementations or are implemented by the modules. */
    val COMMON_SEAMS = setOf(
        "$APP.common.auth.PermissionService", // implemented by the Users module
        "$APP.common.auth.TokenVerifier", // local and external tokens
        "$APP.common.domain.DomainEvent", // implemented by the modules
        "$APP.common.eventbus.EventBus", // in-memory and RabbitMQ
        "$APP.common.eventbus.IntegrationEvent", // implemented by the modules
        "$APP.common.eventbus.IntegrationEventHandler", // implemented by the modules
        "$APP.common.outbox.DomainEventHandler", // implemented by the modules
        "$APP.common.telemetry.SpanExporter", // keeps tracing independent of the OTLP exporter
    )

    /** The only tables the host may name in SQL: catalog views for the startup and readiness checks. */
    val HOST_SQL_TABLES = setOf("information_schema.tables", "information_schema.schemata")

    private val DATABASE_LIBRARIES = listOf("java.sql.", "javax.sql.", "com.zaxxer.", "org.postgresql.")

    private val FRAMEWORKS = listOf(
        "org.springframework.", "org.jetbrains.exposed.", "org.jooq.", "org.hibernate.", "jakarta.", "org.koin.",
        "com.google.inject.", "dagger.",
    )

    // Modules on disk.

    private val MODULE_DECLARATION = Regex("\\bAppModule\\s*\\(\\s*\"(\\d+)\"\\s*,\\s*\"(\\d+)\"")

    /** Each module's schema, as its root declares it in `AppModule("Name", "schema", services)`. */
    fun schemas(project: Project): Map<String, String> = project.moduleNames.mapNotNull { module ->
        project.sources.filter { it.module == module && it.part == "" }.firstNotNullOfOrNull { file ->
            MODULE_DECLARATION.find(file.text.code)?.let { module to file.text.literals[it.groupValues[2].toInt()] }
        }
    }.toMap()

    fun discovery(project: Project): List<String> = buildList {
        val schemas = schemas(project)
        if (project.moduleNames.isEmpty()) add("No modules found under ${project.modulesDir}: put each module in its own folder there.")
        children(project.modulesDir).filter { it.isRegularFile() }
            .forEach { add("${it.name} is outside every module: move it into a module folder.") }
        for (module in project.moduleNames) {
            val schema = schemas[module]
            if (schema == null || !schema.matches(Regex("[a-z][a-z0-9_]*")) || schema == "public") {
                add("Module '$module' declares schema $schema: declare exactly one snake_case schema, never 'public', in its root: AppModule(\"Name\", \"schema\", services).")
            }
        }
        schemas.entries.groupBy { it.value }.filter { it.value.size > 1 }.forEach { (schema, owners) ->
            add("Modules ${owners.map { it.key }} share schema '$schema': give each module a schema of its own.")
        }
    }

    fun layout(project: Project): List<String> = buildList {
        for (module in project.moduleNames) {
            val directory = project.modulesDir.resolve(module)
            PARTS.filterNot { directory.resolve(it).isDirectory() }
                .forEach { add("Module '$module' has no $it package: add modules/$module/$it.") }
            children(directory).filter { it.isDirectory() && it.name !in PARTS }
                .forEach { add("Unexpected package ${it.name} in module '$module': move its files into $PARTS.") }
        }
    }

    fun packagesMatchFolders(project: Project): List<String> = project.sources
        .filter { it.declaredPackage != it.packageName }
        .map { "${it.relative} declares package '${it.declaredPackage}': declare '${it.packageName}', the rules read the folders." }

    // Dependencies between packages.

    private val MODULE_REFERENCE = Regex("$APP\\.modules\\.(\\w+)(?:\\.(\\w+|\\*))?.*")

    /** Another module is reached through its contracts only, by import or by qualified name. */
    fun contractsOnlyAcrossModules(project: Project): List<String> {
        val modules = project.moduleNames.toSet()
        return project.sources.filter { it.module != null }.flatMap { file ->
            file.references.mapNotNull { reference ->
                val (other, part) = MODULE_REFERENCE.matchEntire(reference)?.destructured ?: return@mapNotNull null
                "${file.relative} uses $reference: use only $APP.modules.$other.contracts, or publish an event."
                    .takeIf { other != file.module && other in modules && part != "contracts" }
            }
        }
    }

    /** The composition root sees module roots and contracts, never their insides. */
    fun hostUsesRootsAndContracts(project: Project): List<String> =
        forbid(project, "use the module root or its contracts", { it.packageName.startsWith("$APP.api") }) { _, name ->
            MODULE_REFERENCE.matchEntire(name)?.groupValues?.get(2) in listOf("domain", "features", "database")
        }

    fun commonIsTheSharedKernel(project: Project): List<String> =
        forbid(project, "common knows no module and no host: move the code or add a seam", ::isCommon) { _, name ->
            name.startsWith("$APP.modules.") || name.startsWith("$APP.api.")
        }

    fun contractsArePure(project: Project): List<String> = forbid(
        project, "contracts hold events and interfaces only: move the code into the module", { it.part == "contracts" },
    ) { file, name ->
        isOwnInternal(file, name, "", "domain", "features", "database") || isInfrastructure(name)
    }

    fun domainIsPure(project: Project): List<String> = forbid(
        project, "the domain knows no HTTP, SQL, messaging or use cases: pass values in from the feature",
        { it.part == "domain" || it.packageName == "$APP.common.domain" },
    ) { file, name ->
        isOwnInternal(file, name, "", "features", "database", "contracts") || isInfrastructure(name) ||
            listOf("auth", "database", "eventbus", "inbox", "modules", "outbox", "telemetry", "web")
                .any { name.startsWith("$APP.common.$it.") }
    }

    fun featuresDoNotReachUpOrIntoDrivers(project: Project): List<String> = forbid(
        project, "call the module's database class and leave wiring to the module root", { it.part == "features" },
    ) { file, name ->
        isOwnInternal(file, name, "") || name.startsWith("$APP.api.") || DATABASE_LIBRARIES.any(name::startsWith)
    }

    fun databaseDoesNotReachUp(project: Project): List<String> = forbid(
        project, "SQL code takes values and returns them: move HTTP and use-case logic to features",
        { it.part == "database" },
    ) { file, name ->
        isOwnInternal(file, name, "", "features") || name.startsWith("$APP.api.") ||
            name.startsWith("$APP.common.web.") || name.startsWith("io.ktor.")
    }

    fun databaseDriversStayInCommonDatabase(project: Project): List<String> = forbid(
        project, "go through common.database.Database", { !it.packageName.startsWith("$APP.common.database") },
    ) { _, name -> DATABASE_LIBRARIES.any(name::startsWith) }

    private val ENDPOINT = Regex("\\b(?:get|post|put|delete|patch|route|postSignIn)\\s*\\(\\s*\"\\d+\"")

    fun onlyFeaturesDefineEndpoints(project: Project): List<String> = buildList {
        for (file in project.sources.filter { it.module != null && it.part != "features" }) {
            val allowed = if (file.part == "") listOf("$APP.common.web.ApiRoutes") else emptyList()
            val used = (file.references + file.imports)
                .filter { it.startsWith("io.ktor.") || it.startsWith("$APP.common.web.") }
                .filterNot { it in allowed }
            val routes = ENDPOINT.findAll(file.text.code).any {
                file.text.literals[it.value.substringAfter('"').substringBefore('"').toInt()].startsWith("/")
            }
            if (used.isNotEmpty() || routes) {
                add("${file.relative} handles HTTP (${used.joinToString().ifEmpty { "maps a route" }}): define endpoints in the module's features package.")
            }
        }
    }

    private fun isCommon(file: SourceFile) = file.packageName.startsWith("$APP.common")

    private fun isOwnInternal(file: SourceFile, name: String, vararg parts: String): Boolean {
        val match = MODULE_REFERENCE.matchEntire(name) ?: return false
        val part = match.groupValues[2]
        // The module root is a name directly under the module: a class, not one of the part packages.
        return match.groupValues[1] == file.module && (part in parts || "" in parts && part !in PARTS)
    }

    private fun isInfrastructure(name: String) = name.startsWith("io.ktor.") || DATABASE_LIBRARIES.any(name::startsWith) ||
        name.startsWith("com.rabbitmq.") || name.startsWith("$APP.api.")

    /** Imports and qualified names of the selected files that [forbidden] refuses. */
    private fun forbid(
        project: Project,
        fix: String,
        select: (SourceFile) -> Boolean,
        forbidden: (SourceFile, String) -> Boolean,
    ): List<String> = project.sources.filter(select).flatMap { file ->
        val qualified = EXTERNAL.findAll(file.text.code).map { it.value }
        (file.imports + file.references + qualified).distinct().filter { forbidden(file, it) }
            .map { "${file.relative} uses $it: $fix." }
    }

    private val EXTERNAL = Regex("\\b(?:java\\.sql|javax\\.sql|io\\.ktor|com\\.rabbitmq|com\\.zaxxer|org\\.postgresql)(?:\\.\\w+)+")

    /** Packages never depend on each other in a circle, neither between nor inside modules. */
    fun packagesAreAcyclic(project: Project): List<String> {
        val packages = project.sources.map { it.packageName }.toSet()
        fun packageOf(name: String) = generateSequence(name) { it.substringBeforeLast('.', "").ifEmpty { null } }
            .firstOrNull { it in packages }
        val graph = project.sources.groupBy { it.packageName }.mapValues { (own, files) ->
            files.flatMap { it.references }.mapNotNull(::packageOf).filter { it != own }.toSortedSet()
        }
        val done = mutableSetOf<String>()
        val path = mutableListOf<String>()
        val cycles = mutableListOf<String>()
        fun visit(node: String) {
            if (node in path) {
                val cycle = path.subList(path.indexOf(node), path.size) + node
                cycles += "Package cycle ${cycle.joinToString(" -> ")}: move the shared type down, or publish an event."
                return
            }
            if (node in done) return
            path += node
            graph[node].orEmpty().forEach(::visit)
            path.removeLast()
            done += node
        }
        graph.keys.sorted().forEach(::visit)
        return cycles
    }

    /** The modules, their schemas and their dependencies are the ones modular-monolith.json declares. */
    fun manifest(project: Project, manifest: Path): List<String> = buildList {
        val declared = Json.parseToJsonElement(manifest.readText()).jsonObject.getValue("modules").jsonArray
            .map { it.jsonObject }.associateBy { it.text("name") }
        val schemas = schemas(project)
        if (declared.keys != project.moduleNames.toSet()) {
            add("Modules on disk ${project.moduleNames} differ from modular-monolith.json ${declared.keys}: declare every module in both.")
        }
        for ((module, entry) in declared) {
            if (module in schemas && schemas[module] != entry.text("schema")) {
                add("Module '$module' owns schema '${schemas[module]}' but modular-monolith.json says '${entry.text("schema")}': use the declared one.")
            }
            val dependsOn = (entry.getValue("dependsOn") as JsonArray).map { it.jsonPrimitive.content }.toSet()
            val used = project.sources.filter { it.module == module }.flatMap { it.references }
                .mapNotNull { MODULE_REFERENCE.matchEntire(it)?.groupValues?.get(1) }
                .filter { it != module && it in declared }.toSet()
            (used - dependsOn).forEach {
                add("Module '$module' uses '$it' without declaring it: add it to dependsOn in modular-monolith.json, or remove the reference.")
            }
        }
    }

    private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content

    // Simplicity, checked on the declarations Konsist parses.

    fun konsist(project: Project): KoScope = Konsist.scopeFromExternalDirectory(project.sourceRoot.toString())

    fun interfacesOnlyInContractsAndSeams(project: Project): List<String> = konsist(project)
        .interfaces().withoutSealedModifier()
        .mapNotNull { declaration ->
            val name = declaration.fullyQualifiedName.orEmpty()
            val isContract = Regex("$APP\\.modules\\.\\w+\\.contracts\\..*").matches(name)
            "Interface $name: use a concrete class; interfaces belong in a module's contracts or to a seam listed in Rules.COMMON_SEAMS."
                .takeUnless { isContract || name in COMMON_SEAMS }
        }

    fun noRepositoryServiceOrUnitOfWork(project: Project): List<String> {
        val scope = konsist(project)
        val declarations = scope.classes().map { it.name to it.path } + scope.objects().map { it.name to it.path }
        return declarations.mapNotNull { (name, path) ->
            val inModule = "/modules/" in path.replace('\\', '/')
            val banned = listOf("Repository", "ApplicationService", "UnitOfWork") + if (inModule) listOf("Service") else emptyList()
            "Class $name in $path: use the module database class and a use-case class directly."
                .takeIf { banned.any(name::endsWith) }
        }
    }

    fun noFrameworks(project: Project): List<String> = forbid(
        project, "this runtime wires plain classes and plain SQL", { true },
    ) { _, name -> FRAMEWORKS.any(name::startsWith) }

    fun noNotNullAssertions(project: Project): List<String> = project.sources
        .filter { file -> (listOf(file.text.code) + file.text.templateCode).any { Regex("!!(?!=)").containsMatchIn(it) } }
        .map { "${it.relative} uses !!: handle the null with ?:, requireNotNull or checkNotNull and a message." }

    fun commonIsOrganizedByConcern(project: Project): List<String> = children(project.appDir.resolve("common"))
        .filter { it.isDirectory() && it.name !in COMMON_CONCERNS }
        .map { "Unexpected package common.${it.name}: use one of $COMMON_CONCERNS." }

    // SQL.

    /** `const val` strings of one module, so that SQL templates that name them are read in full. */
    private fun constants(files: List<SourceFile>): Map<String, String> = files.flatMap { file ->
        Regex("\\bconst\\s+val\\s+(\\w+)(?:\\s*:\\s*String)?\\s*=\\s*\"(\\d+)\"").findAll(file.text.code)
            .map { it.groupValues[1] to file.text.literals[it.groupValues[2].toInt()] }.toList()
    }.toMap()

    private val TEMPLATE = Regex("\\$\\{([^{}]*(?:\\{[^{}]*})?[^{}]*)}|\\$([A-Za-z_]\\w*)")

    private fun expand(sql: String, constants: Map<String, String>, depth: Int = 0): String = TEMPLATE.replace(sql) {
        val name = (it.groups[1] ?: it.groups[2])?.value.orEmpty().trim().substringAfterLast('.')
        constants[name]?.takeIf { depth < 3 }?.let { value -> expand(value, constants, depth + 1) } ?: it.value
    }

    private val TEMPLATED_TABLE = Regex("\\b(?:FROM|JOIN|INTO|UPDATE|USING|REFERENCES|TABLE)\\s+\"?\\$[{A-Za-z_]")

    class SqlScan(val tableReferences: Int, val violations: List<String>)

    fun scanSql(project: Project, module: String): SqlScan {
        val schemas = schemas(project)
        val own = schemas[module]
        val files = project.sources.filter { it.module == module }
        val constants = constants(files)
        val violations = linkedSetOf<String>()
        var count = 0
        val foreign = Regex(
            "(?i)\\b(?:FROM|JOIN|USING|INTO|UPDATE)\\s+\"?(?:public|${schemas.values.joinToString("|")})\"?\\s*\\.\\s*\"?\\w+\"?",
        )
        fun verify(sql: String, file: SourceFile): Int {
            val tables = Sql.referencedTables(sql)
            for (table in tables) {
                if (table.schema == null) {
                    violations += "Unqualified SQL table '$table' in ${file.relative}: write '$own.$table'."
                } else if (!table.schema.equals(own, ignoreCase = true)) {
                    violations += "Cross-schema SQL in ${file.relative}: '$table', but the module owns '$own'; ask the owner through its contracts or keep a copy from its events."
                }
            }
            return tables.size
        }
        for (file in files) {
            for (statement in file.text.statements()) {
                val sql = expand(statement, constants)
                if (!Sql.looksLikeSql(sql, schemas.values)) continue
                if (TEMPLATED_TABLE.containsMatchIn(sql)) {
                    violations += "SQL in ${file.relative} takes a table name from a template: write schema.table in the statement."
                }
                count += verify(TEMPLATE.replace(sql, " \\$1 "), file)
            }
            // SQL assembled some other way, such as buildString, still shows a foreign schema.
            foreign.findAll(file.text.literals.joinToString(" ") { expand(it, constants) })
                .forEach { verify(it.value, file) }
        }
        return SqlScan(count, violations.toList())
    }

    fun moduleSqlNamesOnlyItsSchema(project: Project): List<String> =
        project.moduleNames.flatMap { scanSql(project, it).violations }

    fun sqlLivesInDatabasePackages(project: Project): List<String> {
        val schemas = schemas(project).values
        return project.sources.filter { it.module != null && it.part != "database" }.flatMap { file ->
            val constants = constants(project.sources.filter { it.module == file.module })
            file.text.statements().map { expand(it, constants) }
                .filter { Sql.looksLikeSql(it, schemas) && Sql.referencedTables(it).isNotEmpty() }
                .map { "SQL in ${file.relative}: move it to modules/${file.module}/database." }
        }
    }

    /** The tables the host names; [hostSql] refuses any outside [HOST_SQL_TABLES]. */
    fun hostTables(project: Project): List<Pair<String, TableReference>> {
        val schemas = schemas(project).values
        return project.sources.filter { it.packageName.startsWith("$APP.api") }.flatMap { file ->
            file.text.statements().filter { Sql.looksLikeSql(it, schemas) }
                .flatMap { sql -> Sql.referencedTables(sql).map { file.relative to it } }
        }
    }

    fun hostSql(project: Project): List<String> = hostTables(project)
        .filter { (_, table) -> table.toString().lowercase() !in HOST_SQL_TABLES }
        .map { (file, table) -> "Host SQL in $file names '$table': move it into the owning module." }

    fun nothingUsesThePublicSchema(project: Project): List<String> {
        val named = Regex("(?i)\\b(?:FROM|JOIN|INTO|UPDATE|TABLE|REFERENCES|ON|SCHEMA)\\s+\"?public\"?\\b")
        val code = project.sources.filter { file -> file.text.literals.any(named::containsMatchIn) }.map { it.relative }
        val files = filesUnder(project.databaseDir).filter { file ->
            Sql.schemaFileReferences(file.readText()).any { it.startsWith("public.") } ||
                "public" in Sql.schemaFileSchemas(file.readText())
        }.map { it.name }
        return (code + files).map { "$it names the public schema: every object belongs to the schema of its module." }
    }

    /** One baseline `db/<schema>.sql` per module, numbered migrations in `db/<schema>/`, all within that schema. */
    fun schemaFiles(project: Project): List<String> = buildList {
        val schemas = schemas(project)
        val database = project.databaseDir
        val expected = schemas.values.toSet()
        for (schema in expected) {
            if (!database.resolve("$schema.sql").isRegularFile()) {
                add("db/$schema.sql is missing: generate the baseline with scripts/SyncRuntimeSchemas.cs.")
            }
        }
        for (file in filesUnder(database)) {
            val relative = database.relativize(file).invariantSeparatorsPathString
            val folder = relative.substringBeforeLast('/', "")
            val schema = folder.ifEmpty { relative.removeSuffix(".sql") }
            val isBaseline = folder.isEmpty() && relative.endsWith(".sql")
            val isNumbered = folder.isNotEmpty() && Regex("(?!0001)\\d{4}_[a-z0-9_]+\\.sql").matches(file.name)
            if (schema !in expected || !isBaseline && !isNumbered) {
                add("db/$relative is never applied: keep one db/<schema>.sql per module and db/<schema>/0002_name.sql onwards.")
                continue
            }
            val sql = file.readText()
            val references = Sql.schemaFileReferences(sql)
            references.filterNot { it.startsWith("$schema.") }.forEach {
                add("db/$relative names '$it' outside schema '$schema' or without a schema: write $schema.<name>.")
            }
            Sql.schemaFileSchemas(sql).filter { it != schema }.forEach {
                add("db/$relative changes schema '$it': a migration only touches '$schema'.")
            }
            if (isBaseline && references.isEmpty()) add("db/$relative names no table: regenerate the baseline.")
        }
    }
}
