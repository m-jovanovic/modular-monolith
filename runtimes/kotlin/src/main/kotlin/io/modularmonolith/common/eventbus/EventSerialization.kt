package io.modularmonolith.common.eventbus

import io.modularmonolith.common.json.AppJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer

/** The event as camelCase JSON, written with the serializer of its own class. */
internal fun IntegrationEvent.toJson(): String = AppJson.encodeRuntimeClass(this)

/** For values whose class is only known at run time; prefer `encodeToString` everywhere else. */
internal fun Json.encodeRuntimeClass(value: Any): String =
    encodeToString(serializersModule.serializer(value.javaClass), value)
