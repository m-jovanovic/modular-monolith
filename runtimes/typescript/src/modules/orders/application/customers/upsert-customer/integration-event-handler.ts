import {
  type CommandHandler,
  type IIntegrationEventHandler,
  OrbitApplicationError,
} from "../../../../../common/application/index.js";
import type { UserRegisteredIntegrationEvent } from "../../../../users/integration-events/index.js";
import type { UpsertCustomerCommand } from "./command.js";

export function createOrdersUserRegisteredIntegrationEventHandler(
  handler: CommandHandler<UpsertCustomerCommand, void>,
): IIntegrationEventHandler<UserRegisteredIntegrationEvent> {
  return {
    handlerTypeName: "UserRegisteredIntegrationEventHandler",
    async handle(integrationEvent: UserRegisteredIntegrationEvent): Promise<void> {
      const res = await handler.handle({
        customerId: integrationEvent.userId,
        email: integrationEvent.email,
        firstName: integrationEvent.firstName,
        lastName: integrationEvent.lastName,
      });
      if (res.isFailure) {
        throw new OrbitApplicationError("UpsertCustomerCommand", res.error);
      }
    },
  };
}
