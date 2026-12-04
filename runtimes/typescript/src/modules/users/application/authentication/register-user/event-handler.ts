import {
  type DomainEventHandler,
  type IEventBus,
  OrbitApplicationError,
  type QueryHandler,
} from "../../../../../common/application/index.js";
import type { UserRegisteredDomainEvent } from "../../../domain/index.js";
import { createUserRegisteredIntegrationEvent } from "../../../integration-events/index.js";
import type { GetUserQuery, UserResponse } from "../../users/get-user/index.js";

export function createUserRegisteredDomainEventHandler(deps: {
  getUserHandler: QueryHandler<GetUserQuery, UserResponse>;
  eventBus: IEventBus;
}): DomainEventHandler<UserRegisteredDomainEvent> {
  return {
    handlerName: "Users.UserRegisteredDomainEventHandler",
    eventType: "Users.UserRegisteredDomainEvent",
    async handle(domainEvent: UserRegisteredDomainEvent): Promise<void> {
      const res = await deps.getUserHandler.handle({ userId: domainEvent.userId });
      if (res.isFailure) {
        throw new OrbitApplicationError("GetUserQuery", res.error);
      }

      await deps.eventBus.publish(
        createUserRegisteredIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          userId: res.value.id,
          email: res.value.email,
          firstName: res.value.firstName,
          lastName: res.value.lastName,
        }),
      );
    },
  };
}
