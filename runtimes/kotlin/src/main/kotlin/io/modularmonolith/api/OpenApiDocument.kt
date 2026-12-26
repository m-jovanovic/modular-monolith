package io.modularmonolith.api

import io.modularmonolith.common.web.ApiRoute
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put

/** The OpenAPI document that lists every mapped endpoint, its path parameters and the permission it needs. */
fun openApiDocument(routes: List<ApiRoute>): JsonObject = buildJsonObject {
    put("openapi", "3.0.3")
    putJsonObject("info") {
        put("title", "Modular Monolith API (Kotlin runtime)")
        put("version", "1.0.0")
    }
    putJsonObject("paths") {
        for ((template, operations) in routes.groupBy { it.template }.toSortedMap()) {
            putJsonObject(template) {
                operations.sortedBy { it.method.value }.forEach { put(it.method.value.lowercase(), operation(it)) }
            }
        }
    }
    putJsonObject("components") {
        putJsonObject("securitySchemes") {
            putJsonObject("bearer") {
                put("type", "http")
                put("scheme", "bearer")
                put("bearerFormat", "JWT")
            }
        }
    }
}

private fun operation(route: ApiRoute) = buildJsonObject {
    val segments = route.template.trim('/').split('/')
    put("operationId", (listOf(route.method.value.lowercase()) + segments).joinToString("-") { it.trim('{', '}') })
    putJsonArray("tags") { add(tag(segments)) }
    val parameters = segments.filter { it.startsWith('{') }
    if (parameters.isNotEmpty()) {
        putJsonArray("parameters") {
            for (parameter in parameters) {
                addJsonObject {
                    put("name", parameter.trim('{', '}'))
                    put("in", "path")
                    put("required", true)
                    putJsonObject("schema") { put("type", "string") }
                }
            }
        }
    }
    route.permission?.let { permission ->
        put("description", "Requires the permission `$permission`.")
        putJsonArray("security") { addJsonObject { putJsonArray("bearer") {} } }
    }
    putJsonObject("responses") {
        putJsonObject("2XX") { put("description", "Success") }
        putJsonObject("default") { put("description", "Problem details") }
    }
}

/** `/api/users/me` belongs to `Users`; `/health` to `System`. */
private fun tag(segments: List<String>): String =
    if (segments.first() == "api") segments[1].replaceFirstChar(Char::uppercase) else "System"
