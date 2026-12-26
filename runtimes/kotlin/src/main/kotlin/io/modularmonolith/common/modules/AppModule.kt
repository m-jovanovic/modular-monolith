package io.modularmonolith.common.modules

import io.modularmonolith.common.AppConfig
import io.modularmonolith.common.database.Database
import io.modularmonolith.common.eventbus.EventBus
import io.modularmonolith.common.eventbus.Subscriptions
import io.modularmonolith.common.inbox.Inbox
import io.modularmonolith.common.outbox.DomainEventHandlers
import io.modularmonolith.common.outbox.Outbox
import io.modularmonolith.common.outbox.OutboxProcessor
import io.modularmonolith.common.outbox.WakeupSignal
import io.modularmonolith.common.web.ApiRoutes
import kotlin.time.Clock

/** What the host gives every module. */
class ModuleServices(
    val config: AppConfig,
    val database: Database,
    val eventBus: EventBus,
    val subscriptions: Subscriptions,
    val clock: Clock = Clock.System,
)

/**
 * The root of a module: it wires the module's handlers, endpoints, outbox and inbox by hand, and it is all the host
 * sees of the module besides its `contracts`.
 */
abstract class AppModule(val name: String, val schema: String, services: ModuleServices) {
    private val wakeup = WakeupSignal()

    /** Writes this module's domain events, for the module's database class. */
    protected val outbox = Outbox(schema, services.database, wakeup)

    /** Subscribes this module's integration event handlers. */
    protected val inbox = Inbox(schema, services.database, services.subscriptions)

    /** Register a handler here for every domain event the module raises: `domainEvents.on(OrderPlacedHandler(bus))`. */
    protected val domainEvents = DomainEventHandlers()

    val outboxProcessor =
        OutboxProcessor(name, schema, services.database, services.config.outbox, wakeup, domainEvents)

    abstract fun mapEndpoints(routes: ApiRoutes)
}
