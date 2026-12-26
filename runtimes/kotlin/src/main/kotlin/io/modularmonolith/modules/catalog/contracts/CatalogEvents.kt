package io.modularmonolith.modules.catalog.contracts

import io.modularmonolith.common.domain.Money
import io.modularmonolith.common.eventbus.IntegrationEvent
import kotlinx.serialization.Serializable
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** The product went on sale. */
@Serializable
data class ProductPublishedIntegrationEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val productId: Uuid,
    val sku: String,
    val name: String,
    val unitPrice: Money,
    val currency: String,
) : IntegrationEvent

@Serializable
data class ProductPriceUpdatedIntegrationEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val productId: Uuid,
    val sku: String,
    val previousUnitPrice: Money,
    val newUnitPrice: Money,
    val currency: String,
) : IntegrationEvent

/** A product that was on sale no longer is. */
@Serializable
data class ProductDiscontinuedIntegrationEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val productId: Uuid,
    val sku: String,
) : IntegrationEvent
