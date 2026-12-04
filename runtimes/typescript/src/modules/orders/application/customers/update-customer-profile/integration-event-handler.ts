import type { IIntegrationEventHandler } from "../../../../../common/application/index.js";
import type { UserProfileUpdatedIntegrationEvent } from "../../../../users/integration-events/index.js";
import type { OrdersUnitOfWork } from "../../../domain/index.js";

export function createOrdersUserProfileUpdatedIntegrationEventHandler(
  unitOfWork: OrdersUnitOfWork,
): IIntegrationEventHandler<UserProfileUpdatedIntegrationEvent> {
  return {
    handlerTypeName: "UserProfileUpdatedIntegrationEventHandler",
    async handle(integrationEvent: UserProfileUpdatedIntegrationEvent): Promise<void> {
      await unitOfWork.runInTransaction(async ({ customers }) => {
        const existing = await customers.getById(integrationEvent.userId);
        if (!existing) {
          return;
        }
        existing.updateName(integrationEvent.firstName, integrationEvent.lastName);
        await customers.update(existing);
      });
    },
  };
}
