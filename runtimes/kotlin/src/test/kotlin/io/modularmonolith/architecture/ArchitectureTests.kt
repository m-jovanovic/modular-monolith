package io.modularmonolith.architecture

import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.absolute
import kotlin.io.path.isRegularFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The rules of [Rules] on this runtime's sources. They need no database. */
class ArchitectureTests {
    private val project = Project(Path("").absolute())

    private fun holds(violations: List<String>) = assertEquals("", violations.joinToString("\n"))

    @Test
    fun `the scan sees the application`() {
        assertTrue(project.moduleNames.isNotEmpty())
        assertEquals(project.sources.size, Rules.konsist(project).files.size, "Konsist must parse every source file")
        val references = project.moduleNames.sumOf { Rules.scanSql(project, it).tableReferences }
        assertTrue(references >= 5, "Expected the modules' SQL, found only $references table references")
    }

    @Test
    fun `modules are the folders, each with its own schema`() = holds(Rules.discovery(project))

    @Test
    fun `a module has a root, contracts, domain, features and database`() = holds(Rules.layout(project))

    @Test
    fun `packages match folders`() = holds(Rules.packagesMatchFolders(project))

    @Test
    fun `modules use each other only through contracts`() = holds(Rules.contractsOnlyAcrossModules(project))

    @Test
    fun `the host uses only module roots and contracts`() = holds(Rules.hostUsesRootsAndContracts(project))

    @Test
    fun `common knows no module and no host`() = holds(Rules.commonIsTheSharedKernel(project))

    @Test
    fun `contracts depend on no internals`() = holds(Rules.contractsArePure(project))

    @Test
    fun `the domain is pure`() = holds(Rules.domainIsPure(project))

    @Test
    fun `features do not reach up or into drivers`() = holds(Rules.featuresDoNotReachUpOrIntoDrivers(project))

    @Test
    fun `database code does not reach up`() = holds(Rules.databaseDoesNotReachUp(project))

    @Test
    fun `database drivers stay in common database`() = holds(Rules.databaseDriversStayInCommonDatabase(project))

    @Test
    fun `only features define endpoints`() = holds(Rules.onlyFeaturesDefineEndpoints(project))

    @Test
    fun `packages have no cycles`() = holds(Rules.packagesAreAcyclic(project))

    @Test
    fun `modules match the manifest`() = holds(Rules.manifest(project, manifest()))

    @Test
    fun `interfaces exist only in contracts and seams`() {
        holds(Rules.interfacesOnlyInContractsAndSeams(project))
        val declared = Rules.konsist(project).interfaces().mapNotNull { it.fullyQualifiedName }.toSet()
        assertEquals(emptySet(), Rules.COMMON_SEAMS - declared, "remove seams that no longer exist")
    }

    @Test
    fun `no repository, service or unit of work classes`() = holds(Rules.noRepositoryServiceOrUnitOfWork(project))

    @Test
    fun `no framework, ORM or container`() = holds(Rules.noFrameworks(project))

    @Test
    fun `no not-null assertions`() = holds(Rules.noNotNullAssertions(project))

    @Test
    fun `common is organized by concern`() = holds(Rules.commonIsOrganizedByConcern(project))

    @Test
    fun `module SQL names only its own schema`() = holds(Rules.moduleSqlNamesOnlyItsSchema(project))

    @Test
    fun `SQL lives in the database packages`() = holds(Rules.sqlLivesInDatabasePackages(project))

    @Test
    fun `host SQL names only the allowed tables`() {
        holds(Rules.hostSql(project))
        assertEquals(
            Rules.HOST_SQL_TABLES, Rules.hostTables(project).map { it.second.toString() }.toSet(),
            "HOST_SQL_TABLES lists tables the host no longer uses",
        )
    }

    @Test
    fun `nothing uses the public schema`() = holds(Rules.nothingUsesThePublicSchema(project))

    @Test
    fun `schema files stay in their module's schema`() = holds(Rules.schemaFiles(project))

    /** At the repository root, above this runtime; in a generated project it is next to the build file. */
    private fun manifest(): Path = checkNotNull(
        generateSequence(project.root) { it.parent }.map { it.resolve("modular-monolith.json") }
            .firstOrNull { it.isRegularFile() },
    ) { "modular-monolith.json was not found above ${project.root}: run the tests with the repository root mounted." }
}
