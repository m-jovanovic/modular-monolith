package io.modularmonolith.common.json

import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer

/** The JSON of responses, outbox rows and messages: every field is written, also one that holds its default or null. */
val AppJson = Json {
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = true
}

/** Writes a value whose class is only known at run time, such as an event; prefer `encodeToString` elsewhere. */
fun Json.encodeRuntimeClass(value: Any): String = encodeToString(serializersModule.serializer(value.javaClass), value)
