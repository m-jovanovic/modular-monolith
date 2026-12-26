import type { IIntegrationEvent } from "../../../common/event-bus/events.js";

export interface UserRegisteredIntegrationEvent extends IIntegrationEvent {
  readonly eventTypeName: "UserRegisteredIntegrationEvent";
  readonly userId: string;
  readonly email: string;
  readonly firstName: string;
  readonly lastName: string;
}

export function createUserRegisteredIntegrationEvent(params: Omit<UserRegisteredIntegrationEvent, "eventTypeName">): UserRegisteredIntegrationEvent {
  return { ...params, eventTypeName: "UserRegisteredIntegrationEvent" };
}
