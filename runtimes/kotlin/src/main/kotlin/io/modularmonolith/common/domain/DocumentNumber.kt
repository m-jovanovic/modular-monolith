package io.modularmonolith.common.domain

import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.time.Instant
import kotlin.time.toJavaInstant
import kotlin.uuid.Uuid

/** The last 12 hex digits of a UUIDv7: its random part, while the first digits only hold the time. */
fun Uuid.randomTail(): String = toHexString().takeLast(12).uppercase()

/** The number people see for an order or a shipment: `ORD-20261203-9F2C4B7A1D3E`. */
fun documentNumber(prefix: String, id: Uuid, createdAtUtc: Instant): String {
    val date = createdAtUtc.toJavaInstant().atZone(ZoneOffset.UTC).toLocalDate()
    return "$prefix-${date.format(DateTimeFormatter.BASIC_ISO_DATE)}-${id.randomTail()}"
}
