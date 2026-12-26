import type { IIntegrationEvent } from "../../../common/event-bus/events.js";

export interface UserProfileUpdatedIntegrationEvent extends IIntegrationEvent {
  readonly eventTypeName: "UserProfileUpdatedIntegrationEvent";
  readonly userId: string;
  readonly email: string;
  readonly firstName: string;
  readonly lastName: string;
}

export function createUserProfileUpdatedIntegrationEvent(params: Omit<UserProfileUpdatedIntegrationEvent, "eventTypeName">): UserProfileUpdatedIntegrationEvent {
  return { ...params, eventTypeName: "UserProfileUpdatedIntegrationEvent" };
}
