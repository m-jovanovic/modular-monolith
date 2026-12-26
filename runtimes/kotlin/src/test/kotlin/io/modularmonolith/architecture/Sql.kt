package io.modularmonolith.architecture

/** A table named in SQL; the schema is null when it is unqualified. */
data class TableReference(val schema: String?, val table: String) {
    override fun toString() = if (schema == null) table else "$schema.$table"
}

/** Reads the tables a SQL statement or a migration file names. The same parser as the Java runtime's rules. */
object Sql {
    private const val IDENT = "(?:\"[^\"]+\"|[a-zA-Z_]\\w*)"

    private fun pattern(regex: String) =
        Regex(regex.replace("IDENT", IDENT), setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    private val NOISE = pattern("'(?:''|[^'])*+'|--[^\\n]*|/\\*.*?\\*/")
    private val DISTINCT_FROM = pattern("\\bIS\\s+(?:NOT\\s+)?DISTINCT\\s+FROM\\b")
    private val GROUP = pattern("(\\b(?:FROM|JOIN|EXTRACT|SUBSTRING|TRIM|OVERLAY)\\s*)?\\(([^()]*)\\)")
    private val SUBQUERY = pattern("^\\s*(?:SELECT|WITH|VALUES)\\b")
    private val CTE = pattern(
        "(?:\\bWITH\\s+(?:RECURSIVE\\s+)?|,\\s*)(IDENT)\\s*(?:\\[\\]\\s*)?AS\\s+(?:(?:NOT\\s+)?MATERIALIZED\\s+)?\\[\\]",
    )
    private val CLAUSE_END = pattern(
        "[\\s\\]'](?:WHERE|GROUP|HAVING|ORDER|LIMIT|OFFSET|FETCH|FOR|UNION|INTERSECT|EXCEPT|RETURNING|WINDOW|SET|VALUES" +
            "|SELECT)\\b|;",
    )
    private val CLAUSE_START = pattern("\\b(?:FROM|JOIN|MERGE\\s+INTO)\\b")
    private val SOURCE = pattern(
        "(?:,|\\b(?:FROM|JOIN|USING)\\b)\\s*(?:(?:ONLY|LATERAL)\\s+)?(IDENT)(?:\\s*\\.\\s*(IDENT))?(\\s*\\[\\])?",
    )
    private val TARGET = pattern(
        "(\\b(?:FOR|KEY|DO|ON)\\s+)?\\b(?:INTO|UPDATE|REFERENCES|TRUNCATE(?:\\s+TABLE)?" +
            "|(?:CREATE|ALTER|DROP|LOCK)\\s+TABLE(?:\\s+IF(?:\\s+NOT)?\\s+EXISTS)?" +
            "|INDEX\\s+(?:CONCURRENTLY\\s+)?(?:IF\\s+NOT\\s+EXISTS\\s+)?IDENT\\s+ON)" +
            "\\s+(?:ONLY\\s+)?(IDENT)(?:\\s*\\.\\s*(IDENT))?",
    )
    private val NOT_A_TABLE = setOf("SET", "ON", "OR", "OF", "ONLY", "LATERAL")

    /** SQL, or a piece of it that names a table of any module. */
    fun looksLikeSql(text: String, schemas: Collection<String>): Boolean = Regex(
        "(?i)\\b(?:(?:SELECT|INSERT\\s+INTO|MERGE\\s+INTO|UPDATE|DELETE\\s+FROM|TRUNCATE" +
            "|CREATE\\s+(?:TABLE|(?:UNIQUE\\s+)?INDEX))\\s|(?:FROM|JOIN|USING|INTO|UPDATE)\\s+\"?(?:" +
            (schemas + "public").joinToString("|") + ")\"?\\s*\\.)",
    ).containsMatchIn(text)

    /**
     * Every table the SQL names. Commas only separate tables inside a FROM list, so each parenthesised group is read
     * on its own, innermost first, and then replaced by `[]`: what is left is flat clauses. CTE names and unqualified
     * function calls are not tables.
     */
    fun referencedTables(sql: String): List<TableReference> {
        val tables = mutableListOf<TableReference>()
        val ctes = sortedSetOf(String.CASE_INSENSITIVE_ORDER)
        var text = NOISE.replace(sql) { if (it.value.startsWith("'")) "''" else " " }
        text = DISTINCT_FROM.replace(text, "=").replace('[', '(').replace(']', ')')
        while (true) {
            val group = GROUP.find(text) ?: break
            val before = group.groups[1]?.value.orEmpty()
            val body = group.groupValues[2]
            when (before.trim().uppercase()) {
                // FROM (a JOIN b ON ...) is a list of tables, not a subquery.
                "FROM", "JOIN" -> readClauses(if (SUBQUERY.containsMatchIn(body)) body else "FROM $body", tables, ctes)
                // Any other group: a subquery, a CTE, a column list or call arguments.
                "" -> readClauses(body, tables, ctes)
                // EXTRACT(field FROM source) and its kind name no table.
            }
            text = text.substring(0, group.range.first) + before + " [] " + text.substring(group.range.last + 1)
        }
        // A parenthesis without its pair comes from SQL split over several strings.
        readClauses(text.replace("(", " [] ;").replace(")", ";"), tables, ctes)
        return tables.filterNot { it.schema == null && it.table in ctes }
    }

    private fun readClauses(text: String, tables: MutableList<TableReference>, ctes: MutableSet<String>) {
        CTE.findAll(text).forEach { ctes += it.groupValues[1].replace("\"", "") }
        for (clause in CLAUSE_END.split(text)) {
            val start = CLAUSE_START.find(clause) ?: continue
            for (source in SOURCE.findAll(clause.substring(start.range.first))) {
                val isCall = source.groups[3] != null
                if (source.groups[2] != null || !isCall) add(tables, source.groupValues[1], source.groups[2]?.value)
            }
        }
        for (target in TARGET.findAll(text)) {
            if (target.groups[1] == null) add(tables, target.groupValues[2], target.groups[3]?.value)
        }
    }

    private fun add(tables: MutableList<TableReference>, first: String, table: String?) {
        if (table != null) {
            tables += TableReference(first.replace("\"", ""), table.replace("\"", ""))
        } else if (first.uppercase() !in NOT_A_TABLE) {
            tables += TableReference(null, first.replace("\"", ""))
        }
    }

    // Schema files are scanned as text, with comments, string literals and the uses of FROM and UPDATE that name no
    // table removed first.
    private val FILE_NOISE = Regex("(?s)--[^\\n]*|/\\*.*?\\*/|'(?:[^']|'')*'")
    private val FILE_NO_REFERENCE = Regex(
        "(?i)\\b(?:(?:ON|DO|FOR|KEY|BEFORE|AFTER|OR)\\s+UPDATE|DISTINCT\\s+FROM|EXTRACT\\s*\\(\\s*\\w+\\s+FROM)\\b",
    )
    private val FILE_CTE = Regex("(?i)\\b(\\w+)\\s+AS\\s+(?:(?:NOT\\s+)?MATERIALIZED\\s+)?\\(")
    private val FILE_TABLE = Regex(
        "(?i)\\b(FROM|JOIN|(?:INSERT|MERGE)\\s+INTO|UPDATE|REFERENCES|TRUNCATE(?:\\s+TABLE)?" +
            "|(?:TABLE|VIEW|SEQUENCE|(?:DROP|ALTER)\\s+INDEX|(?:CREATE(?:\\s+OR\\s+REPLACE)?|DROP|ALTER)\\s+(?:TYPE|FUNCTION|PROCEDURE))(?:\\s+IF\\s+(?:NOT\\s+)?EXISTS)?" +
            "|INDEX\\b[^;()]*?\\sON)" +
            "(?:\\s+ONLY)?\\s+([a-z_]\\w*(?:\\.\\w+)?)(\\s*\\()?",
    )
    private val FILE_SCHEMA = Regex(
        "(?i)\\b(?:(?:CREATE|ALTER|DROP)\\s+SCHEMA(?:\\s+IF\\s+(?:NOT\\s+)?EXISTS)?|SET\\s+SCHEMA)\\s+(\\w+)",
    )

    /** Every table, view, sequence, type and index a schema file names, lowercased and as written (schema.table). */
    fun schemaFileReferences(file: String): List<String> {
        val sql = FILE_NO_REFERENCE.replace(clean(file), " ")
        val ctes = FILE_CTE.findAll(sql).map { it.groupValues[1].lowercase() }.toSet()
        return FILE_TABLE.findAll(sql).mapNotNull { match ->
            val reference = match.groupValues[2].lowercase()
            val reads = match.groupValues[1].uppercase().let { it == "FROM" || it == "JOIN" }
            // FROM and JOIN can also name a common table expression or call a function.
            reference.takeIf { !reads || match.groups[3] == null && it !in ctes }
        }.toList()
    }

    /** The schemas a schema file creates, changes, drops or moves objects into. */
    fun schemaFileSchemas(file: String): List<String> =
        FILE_SCHEMA.findAll(clean(file)).map { it.groupValues[1].lowercase() }.toList()

    private fun clean(file: String) = FILE_NOISE.replace(file, " ").replace("\"", "")
}
