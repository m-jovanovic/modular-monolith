import type { IIntegrationEvent } from "../../../common/application/index.js";

export interface UserRegisteredIntegrationEvent extends IIntegrationEvent {
  readonly eventTypeName: "UserRegisteredIntegrationEvent";
  readonly userId: string;
  readonly email: string;
  readonly firstName: string;
  readonly lastName: string;
}

export function createUserRegisteredIntegrationEvent(params: {
  id: string;
  occurredOnUtc: Date;
  userId: string;
  email: string;
  firstName: string;
  lastName: string;
}): UserRegisteredIntegrationEvent {
  return {
    id: params.id,
    eventTypeName: "UserRegisteredIntegrationEvent",
    occurredOnUtc: params.occurredOnUtc,
    userId: params.userId,
    email: params.email,
    firstName: params.firstName,
    lastName: params.lastName,
  };
}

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
