package io.modularmonolith.modules.catalog.domain

import io.modularmonolith.common.domain.DomainEvent
import io.modularmonolith.common.domain.Money
import kotlinx.serialization.Serializable
import kotlin.time.Instant
import kotlin.uuid.Uuid

@Serializable
data class ProductPublishedDomainEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val productId: Uuid,
    val sku: String,
    val name: String,
    val unitPrice: Money,
    val currency: String,
) : DomainEvent

@Serializable
data class ProductPriceUpdatedDomainEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val productId: Uuid,
    val sku: String,
    val previousUnitPrice: Money,
    val newUnitPrice: Money,
    val currency: String,
) : DomainEvent

@Serializable
data class ProductDiscontinuedDomainEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val productId: Uuid,
    val sku: String,
) : DomainEvent
