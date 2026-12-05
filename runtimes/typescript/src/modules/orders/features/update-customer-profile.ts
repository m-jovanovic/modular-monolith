import { OrdersDb } from "../database/orders-db.js";
import type { IIntegrationEventHandler } from "../../../common/application/index.js";
import type { UserProfileUpdatedIntegrationEvent } from "../../users/contracts/index.js";

export function createOrdersUserProfileUpdatedIntegrationEventHandler(
  db: OrdersDb,
): IIntegrationEventHandler<UserProfileUpdatedIntegrationEvent> {
  return {
    handlerTypeName: "UserProfileUpdatedIntegrationEventHandler",
    async handle(integrationEvent: UserProfileUpdatedIntegrationEvent): Promise<void> {
      await db.runInTransaction(async ({ customers }) => {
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
