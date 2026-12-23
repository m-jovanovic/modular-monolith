package io.modularmonolith.common.json

import kotlinx.serialization.json.Json

/** The JSON of responses, outbox rows and messages: every field is written, also one that holds its default or null. */
val AppJson = Json {
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = true
}
