import type { IIntegrationEventHandler } from "../../../common/event-bus/events.js";
import type { UserProfileUpdatedIntegrationEvent } from "../../users/contracts/index.js";
import { type UpsertCustomerCommandHandler, upsertCustomerProfile } from "./upsert-customer.js";

export function createOrdersUserProfileUpdatedIntegrationEventHandler(
  handler: UpsertCustomerCommandHandler,
): IIntegrationEventHandler<UserProfileUpdatedIntegrationEvent> {
  return {
    handlerTypeName: "UserProfileUpdatedIntegrationEventHandler",
    handle: (event) => upsertCustomerProfile(handler, event),
  };
}
