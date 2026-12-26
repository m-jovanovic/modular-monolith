package io.modularmonolith.modules.orders.features

import io.modularmonolith.common.eventbus.IntegrationEventHandler
import io.modularmonolith.modules.orders.database.OrdersDb
import io.modularmonolith.modules.orders.domain.Customer
import io.modularmonolith.modules.users.contracts.UserProfileUpdatedIntegrationEvent
import io.modularmonolith.modules.users.contracts.UserRegisteredIntegrationEvent
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** Copies a user's profile into this module. Either Users event may come first, and the newest profile wins. */
class UpsertCustomer(private val db: OrdersDb, private val clock: Clock) {
    suspend fun handle(userId: Uuid, email: String, firstName: String, lastName: String, occurredOnUtc: Instant) {
        db.upsertProfile(Customer.fromProfile(userId, email, firstName, lastName, clock.now(), occurredOnUtc))
    }
}

class UserRegisteredHandler(private val useCase: UpsertCustomer) :
    IntegrationEventHandler<UserRegisteredIntegrationEvent> {
    override suspend fun handle(event: UserRegisteredIntegrationEvent) =
        with(event) { useCase.handle(userId, email, firstName, lastName, occurredOnUtc) }
}

class UserProfileUpdatedHandler(private val useCase: UpsertCustomer) :
    IntegrationEventHandler<UserProfileUpdatedIntegrationEvent> {
    override suspend fun handle(event: UserProfileUpdatedIntegrationEvent) =
        with(event) { useCase.handle(userId, email, firstName, lastName, occurredOnUtc) }
}
