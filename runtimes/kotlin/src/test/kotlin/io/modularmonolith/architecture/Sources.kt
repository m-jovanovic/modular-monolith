package io.modularmonolith.architecture

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.walk

/** A runtime directory on disk: the real one, or a small sample tree of a negative test. */
class Project(val root: Path) {
    val sourceRoot: Path = root.resolve("src/main/kotlin")
    val appDir: Path = sourceRoot.resolve("io/modularmonolith")
    val modulesDir: Path = appDir.resolve("modules")
    val databaseDir: Path = root.resolve("src/main/resources/db")

    val sources: List<SourceFile> by lazy {
        filesUnder(sourceRoot).filter { it.extension == "kt" }.map {
            SourceFile(it, sourceRoot.relativize(it).invariantSeparatorsPathString, KotlinText.of(it.readText()))
        }
    }

    val moduleNames: List<String> get() = children(modulesDir).filter { it.isDirectory() }.map { it.fileName.toString() }
}

fun children(directory: Path): List<Path> =
    if (directory.isDirectory()) directory.listDirectoryEntries().sorted() else emptyList()

fun filesUnder(directory: Path): List<Path> =
    if (directory.exists()) directory.walk().filter(Files::isRegularFile).sorted().toList() else emptyList()

class SourceFile(val path: Path, val relative: String, val text: KotlinText) {
    /** `io.modularmonolith.modules.catalog.features`, from the directory; a rule checks the declared one matches. */
    val packageName: String = relative.substringBeforeLast('/', "").replace('/', '.')

    /** `catalog` for a file of that module, else null. */
    val module: String? = packageName.substringAfter("$APP.modules.", "").substringBefore('.').ifEmpty { null }

    /** `contracts`, `features`, ... or "" for the module root. */
    val part: String = module?.let { packageName.substringAfter("$APP.modules.$it", "").removePrefix(".").substringBefore('.') }
        .orEmpty()

    /** Every `io.modularmonolith...` name the file uses: imports, qualified references and names in strings. */
    val references: Set<String> by lazy {
        val searched = (listOf(text.code) + text.templateCode + text.literals).joinToString("\n")
            .replace("`", "")
            .lineSequence().filterNot { it.trimStart().startsWith("package ") }.joinToString("\n")
        REFERENCE.findAll(searched).map { it.value.replace(Regex("\\s"), "") }.toSet()
    }

    /** Imported names, with `.*` for a wildcard; aliases are dropped. */
    val imports: List<String> by lazy { IMPORT.findAll(text.code).map { it.groupValues[1] }.toList() }

    val declaredPackage: String get() = PACKAGE.find(text.code)?.groupValues?.get(1).orEmpty()

    private companion object {
        val REFERENCE = Regex("\\bio\\s*\\.\\s*modularmonolith(?:\\s*\\.\\s*(?:\\w+|\\*))+")
        val IMPORT = Regex("(?m)^\\s*import\\s+([\\w.`]+(?:\\.\\*)?)")
        val PACKAGE = Regex("(?m)^\\s*package\\s+([\\w.]+)")
    }
}

const val APP = "io.modularmonolith"

/**
 * Kotlin source split into code and string literals: comments are dropped and the literal number N is left in the code
 * as `"N"`. Block comments nest, raw strings have no escapes, and the code inside `${...}` is kept in [templateCode].
 */
class KotlinText private constructor(val code: String, val literals: List<String>, val templateCode: List<String>) {
    /** The literals, with those joined by `+` read as one; whatever else is joined in becomes `$1`. */
    fun statements(): List<String> = (listOf(code) + templateCode).flatMap { fragment ->
        JOINED.findAll(fragment).map { joined ->
            OPERAND.findAll(joined.value).joinToString("") { operand ->
                operand.groups[1]?.let { literals[it.value.toInt()] } ?: " \$1 "
            }
        }.toList()
    }

    private class Lexer(private val source: String) {
        private var at = 0
        val literals = mutableListOf<String>()
        val templateCode = mutableListOf<String>()

        /** Reads code up to the end of the source, or, inside a template, up to its closing brace. */
        fun code(inTemplate: Boolean): String {
            val out = StringBuilder()
            var braces = 0
            while (at < source.length) {
                when {
                    source.startsWith("//", at) -> while (at < source.length && source[at] != '\n') at++
                    source.startsWith("/*", at) -> {
                        skipComment()
                        out.append(' ')
                    }
                    source.startsWith("\"\"\"", at) -> out.append('"').append(string(raw = true)).append('"')
                    source[at] == '"' -> out.append('"').append(string(raw = false)).append('"')
                    source[at] == '\'' -> {
                        at++
                        while (at < source.length && source[at] != '\'') at += if (source[at] == '\\') 2 else 1
                        at++
                        out.append("' '")
                    }
                    else -> {
                        val next = source[at++]
                        if (inTemplate && next == '{') braces++
                        if (inTemplate && next == '}' && braces-- == 0) return out.toString()
                        out.append(next)
                    }
                }
            }
            return out.toString()
        }

        private fun skipComment() {
            var depth = 0
            do {
                when {
                    source.startsWith("/*", at) -> {
                        depth++
                        at += 2
                    }
                    source.startsWith("*/", at) -> {
                        depth--
                        at += 2
                    }
                    else -> at++
                }
            } while (depth > 0 && at < source.length)
        }

        private fun string(raw: Boolean): Int {
            at += if (raw) 3 else 1
            val value = StringBuilder()
            while (at < source.length) {
                if (raw && source.startsWith("\"\"\"", at)) {
                    // Quotes before the closing three belong to the string.
                    while (source.startsWith("\"\"\"\"", at)) value.append(source[at++])
                    at += 3
                    break
                }
                if (!raw && source[at] == '"') {
                    at++
                    break
                }
                if (!raw && source[at] == '\\') {
                    value.append(escape())
                } else if (source.startsWith("\${", at)) {
                    at += 2
                    val expression = code(inTemplate = true)
                    templateCode += expression
                    value.append("\${").append(expression).append('}')
                } else {
                    value.append(source[at++])
                }
            }
            literals += value.toString()
            return literals.lastIndex
        }

        private fun escape(): Char {
            val next = source[at + 1]
            at += 2
            return when (next) {
                'n' -> '\n'
                't' -> '\t'
                'r' -> '\r'
                'b' -> '\b'
                'u' -> source.substring(at, at + 4).toInt(16).toChar().also { at += 4 }
                else -> next
            }
        }
    }

    companion object {
        private val JOINED = Regex("\"\\d+\"(?:\\s*\\+\\s*(?:\"\\d+\"|[\\w.]+(?:\\([^()]*\\))?))*+")
        private val OPERAND = Regex("\"(\\d+)\"|[\\w.]+(?:\\([^()]*\\))?")

        fun of(source: String): KotlinText {
            val lexer = Lexer(source)
            val code = lexer.code(inTemplate = false)
            return KotlinText(code, lexer.literals, lexer.templateCode)
        }
    }
}
