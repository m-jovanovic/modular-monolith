import type { IIntegrationEvent } from "../../../common/application/index.js";

export interface UserProfileUpdatedIntegrationEvent extends IIntegrationEvent {
  readonly eventTypeName: "UserProfileUpdatedIntegrationEvent";
  readonly userId: string;
  readonly firstName: string;
  readonly lastName: string;
}

export function createUserProfileUpdatedIntegrationEvent(params: {
  id: string;
  occurredOnUtc: Date;
  userId: string;
  firstName: string;
  lastName: string;
}): UserProfileUpdatedIntegrationEvent {
  return {
    id: params.id,
    eventTypeName: "UserProfileUpdatedIntegrationEvent",
    occurredOnUtc: params.occurredOnUtc,
    userId: params.userId,
    firstName: params.firstName,
    lastName: params.lastName,
  };
}
