package io.modularmonolith.modules.users.features

import io.modularmonolith.common.auth.PasswordHasher
import io.modularmonolith.common.database.recoverUniqueViolation
import io.modularmonolith.common.domain.Ok
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.email
import io.modularmonolith.common.domain.maxLength
import io.modularmonolith.common.domain.minLength
import io.modularmonolith.common.domain.notBlank
import io.modularmonolith.common.domain.validate
import io.modularmonolith.common.eventbus.EventBus
import io.modularmonolith.common.outbox.DomainEventHandler
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.created
import io.modularmonolith.common.web.problem
import io.modularmonolith.common.web.toReply
import io.modularmonolith.modules.users.contracts.UserRegisteredIntegrationEvent
import io.modularmonolith.modules.users.database.UserQueries
import io.modularmonolith.modules.users.database.UsersDb
import io.modularmonolith.modules.users.domain.Role
import io.modularmonolith.modules.users.domain.User
import io.modularmonolith.modules.users.domain.UserErrors
import io.modularmonolith.modules.users.domain.UserRegisteredDomainEvent
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.uuid.Uuid

class RegisterUser(private val db: UsersDb, private val passwords: PasswordHasher, private val clock: Clock) {
    @Serializable
    data class Command(
        val email: String = "",
        val password: String = "",
        val firstName: String = "",
        val lastName: String = "",
    )

    /** Only the demo seeder and the first administrator pass a [role]; the endpoint cannot. */
    suspend fun handle(command: Command, role: Role = Role.Customer): Result<Uuid> {
        validate {
            field("Email", command.email).notBlank().maxLength(256).email()
            field("Password", command.password).notBlank().minLength(8).maxLength(128)
            field("FirstName", command.firstName).notBlank().maxLength(100)
            field("LastName", command.lastName).notBlank().maxLength(100)
        }?.let { return it }

        val email = User.normalizeEmail(command.email)
        if (db.emailExists(email)) return UserErrors.emailAlreadyInUse
        // Hashed outside a transaction: it takes long enough to starve the pool otherwise.
        val user = User.register(
            email, command.firstName, command.lastName, passwords.hash(command.password), role, clock.now(),
        )
        return recoverUniqueViolation(UsersDb.EMAIL_INDEX, onViolation = { UserErrors.emailAlreadyInUse }) {
            db.transaction { db.insert(user) }
            Ok(user.id)
        }
    }
}

class UserRegisteredHandler(private val users: UserQueries, private val bus: EventBus) :
    DomainEventHandler<UserRegisteredDomainEvent> {
    override suspend fun handle(event: UserRegisteredDomainEvent) {
        val user = checkNotNull(users.user(event.userId)) { "The registered user ${event.userId} does not exist." }
        bus.publish(
            UserRegisteredIntegrationEvent(
                event.id, event.occurredOnUtc, user.id, user.email, user.firstName, user.lastName,
            ),
        )
    }
}

@Serializable
private class UserRegistered(val userId: Uuid)

fun ApiRoutes.registerUser(useCase: RegisterUser, isOidc: Boolean) = postSignIn("/api/users/register") {
    val command = body<RegisterUser.Command>()
    if (isOidc) {
        problem(UserErrors.localAuthDisabled("registration"))
    } else {
        useCase.handle(command).toReply { id -> created("/api/users/$id", UserRegistered(id)) }
    }
}
