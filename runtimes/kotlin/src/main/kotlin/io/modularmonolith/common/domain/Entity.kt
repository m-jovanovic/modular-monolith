package io.modularmonolith.common.domain

/** An aggregate that collects the domain events its changes raise until the module's database writes them. */
abstract class Entity {
    private val raised = mutableListOf<DomainEvent>()

    protected fun raise(event: DomainEvent) {
        raised += event
    }

    /** Hands over the raised events; a second call returns none, so an event is never written twice. */
    fun takeDomainEvents(): List<DomainEvent> = raised.toList().also { raised.clear() }
}
