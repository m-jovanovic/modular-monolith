package io.modularmonolith.common.json

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A request body that is not JSON, or holds a value of the wrong type for a field. */
class InvalidJsonException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Reads request bodies the way conformance spec 5.1 fixes them, which kotlinx.serialization alone does not:
 * - a missing field takes the default its request class declares, and is then validated;
 * - a null string is "" and a null list is empty, but null for a number, boolean or UUID is unreadable;
 * - a quoted number, a fraction for an integer or a number for a string is unreadable instead of being converted.
 *
 * It checks the parsed tree against the class's own descriptor, so a request class needs no annotations besides
 * `@Serializable`.
 */
object RequestJson {
    private const val MAX_DEPTH = 64
    private val INTEGER = Regex("-?(0|[1-9][0-9]*)")
    private val NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")
    private val UUID = Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")

    fun <T> decode(deserializer: DeserializationStrategy<T>, body: String): T = try {
        val tree = AppJson.parseToJsonElement(body)
        requireWellFormed(tree, 0)
        AppJson.decodeFromJsonElement(deserializer, conform(tree, deserializer.descriptor, "$"))
    } catch (e: SerializationException) {
        throw InvalidJsonException("The request body is not valid JSON for this endpoint.", e)
    } catch (e: IllegalArgumentException) {
        throw InvalidJsonException("The request body is not valid JSON for this endpoint.", e)
    }

    /** The parser accepts any bare word as a value, also in fields the request class does not have. */
    private fun requireWellFormed(element: JsonElement, depth: Int, password: Boolean = false) {
        if (depth > MAX_DEPTH) {
            throw InvalidJsonException("The request body is nested too deeply.")
        }
        when (element) {
            is JsonObject -> element.forEach { (key, value) ->
                requireText(key, false)
                requireWellFormed(value, depth + 1, key == "password")
            }
            is JsonArray -> element.forEach { requireWellFormed(it, depth + 1) }
            is JsonPrimitive -> if (element.isString) {
                requireText(element.content, password)
            } else if (element !is JsonNull) {
                val literal = element.content
                if (literal != "true" && literal != "false" && !NUMBER.matches(literal)) {
                    throw InvalidJsonException("'$literal' is not a JSON value.")
                }
            }
        }
    }

    /** PostgreSQL text cannot contain NUL. Passwords are hashed before they reach the database. */
    private fun requireText(text: String, password: Boolean) {
        val hasSurrogate = text.any { it in '\ud800'..'\udfff' }
        if ((!password && '\u0000' in text) || (hasSurrogate && !Charsets.UTF_8.newEncoder().canEncode(text))) {
            throw InvalidJsonException("The request contains invalid text.")
        }
    }

    private fun conform(element: JsonElement, expected: SerialDescriptor, path: String): JsonElement {
        if (element is JsonNull && expected.isNullable) {
            return element
        }
        return when (expected.kind) {
            StructureKind.CLASS -> conformObject(element, expected, path)
            StructureKind.LIST -> when (element) {
                is JsonNull -> JsonArray(emptyList())
                is JsonArray -> JsonArray(
                    element.mapIndexed { i, item -> conform(item, expected.getElementDescriptor(0), "$path[$i]") },
                )
                else -> throw wrongType(path, "a list")
            }
            PrimitiveKind.STRING -> when {
                expected.serialName.startsWith("kotlin.uuid.Uuid") -> element.requireString(path, UUID, "a UUID")
                element is JsonNull -> JsonPrimitive("")
                else -> element.requireString(path, null, "a string")
            }
            PrimitiveKind.INT, PrimitiveKind.LONG -> element.requireLiteral(path, "an integer", INTEGER::matches)
            PrimitiveKind.DOUBLE -> element.requireLiteral(path, "a number", NUMBER::matches)
            PrimitiveKind.BOOLEAN ->
                element.requireLiteral(path, "true or false") { it == "true" || it == "false" }
            else -> error("Request bodies do not support ${expected.serialName}; add it to RequestJson.")
        }
    }

    private fun conformObject(element: JsonElement, expected: SerialDescriptor, path: String): JsonObject {
        if (element !is JsonObject) {
            throw wrongType(path, "an object")
        }
        val fields = element.toMutableMap()
        for (index in 0 until expected.elementsCount) {
            val name = expected.getElementName(index)
            check(expected.isElementOptional(index)) {
                "${expected.serialName}.$name needs a default value: a missing field takes it (conformance spec 5.1)."
            }
            fields.computeIfPresent(name) { _, value ->
                conform(value, expected.getElementDescriptor(index), "$path.$name")
            }
        }
        return JsonObject(fields)
    }

    private fun JsonElement.requireString(path: String, format: Regex?, wanted: String): JsonPrimitive {
        if (this !is JsonPrimitive || !isString || format?.matches(content) == false) {
            throw wrongType(path, wanted)
        }
        return this
    }

    private fun JsonElement.requireLiteral(path: String, wanted: String, matches: (String) -> Boolean): JsonPrimitive {
        if (this !is JsonPrimitive || isString || !matches(content)) {
            throw wrongType(path, wanted)
        }
        return this
    }

    private fun wrongType(path: String, wanted: String) = InvalidJsonException("$path must be $wanted.")
}
