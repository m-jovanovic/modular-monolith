import type { DomainEventHandler, IEventBus } from "../../../../../common/application/index.js";
import type { UserProfileUpdatedDomainEvent } from "../../../domain/index.js";
import { createUserProfileUpdatedIntegrationEvent } from "../../../integration-events/index.js";

export function createUserProfileUpdatedDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<UserProfileUpdatedDomainEvent> {
  return {
    handlerName: "Users.UserProfileUpdatedDomainEventHandler",
    eventType: "Users.UserProfileUpdatedDomainEvent",
    async handle(domainEvent: UserProfileUpdatedDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createUserProfileUpdatedIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          userId: domainEvent.userId,
          firstName: domainEvent.firstName,
          lastName: domainEvent.lastName,
        }),
      );
    },
  };
}
