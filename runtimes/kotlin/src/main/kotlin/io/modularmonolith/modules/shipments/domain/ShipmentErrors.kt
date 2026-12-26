package io.modularmonolith.modules.shipments.domain

import io.modularmonolith.common.domain.DomainError
import kotlin.uuid.Uuid

object ShipmentErrors {
    fun notFound(id: Uuid) = DomainError.NotFound("Shipments.NotFound", "Shipment '$id' was not found.")

    fun invalidTransition(current: ShipmentStatus, action: String) = DomainError.Conflict(
        "Shipments.InvalidTransition", "Cannot perform '$action' when shipment is in status '$current'.",
    )
}
