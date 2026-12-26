package io.modularmonolith.modules.users.features

import io.modularmonolith.common.domain.Done
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.maxLength
import io.modularmonolith.common.domain.notBlank
import io.modularmonolith.common.domain.validate
import io.modularmonolith.common.eventbus.EventBus
import io.modularmonolith.common.outbox.DomainEventHandler
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.toNoContent
import io.modularmonolith.modules.users.contracts.UserProfileUpdatedIntegrationEvent
import io.modularmonolith.modules.users.database.UsersDb
import io.modularmonolith.modules.users.domain.UserErrors
import io.modularmonolith.modules.users.domain.UserProfileUpdatedDomainEvent
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.uuid.Uuid

class UpdateUserProfile(private val db: UsersDb, private val clock: Clock) {
    @Serializable
    data class Command(val firstName: String = "", val lastName: String = "")

    suspend fun handle(userId: Uuid, command: Command): Result<Unit> {
        validate {
            field("FirstName", command.firstName).notBlank().maxLength(100)
            field("LastName", command.lastName).notBlank().maxLength(100)
        }?.let { return it }

        return db.transaction {
            val user = db.lockUser(userId) ?: return@transaction UserErrors.notFound(userId)
            // The clock is read under the row lock, so the events of two updates are stamped in commit order.
            if (user.updateProfile(command.firstName, command.lastName, clock.now())) db.updateProfile(user)
            Done
        }
    }
}

class UserProfileUpdatedHandler(private val bus: EventBus) : DomainEventHandler<UserProfileUpdatedDomainEvent> {
    override suspend fun handle(event: UserProfileUpdatedDomainEvent) = bus.publish(
        with(event) {
            UserProfileUpdatedIntegrationEvent(id, occurredOnUtc, userId, email, firstName, lastName)
        },
    )
}

fun ApiRoutes.updateUserProfile(useCase: UpdateUserProfile) =
    put("/api/users/me/profile", permission = "users:read") {
        useCase.handle(user.userId, body()).toNoContent()
    }
