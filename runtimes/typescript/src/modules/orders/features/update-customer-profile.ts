import { OrdersDb } from "../database/orders-db.js";
import type { IIntegrationEventHandler } from "../../../common/event-bus/events.js";
import type { UserProfileUpdatedIntegrationEvent } from "../../users/contracts/index.js";

export function createOrdersUserProfileUpdatedIntegrationEventHandler(
  db: OrdersDb,
): IIntegrationEventHandler<UserProfileUpdatedIntegrationEvent> {
  return {
    handlerTypeName: "UserProfileUpdatedIntegrationEventHandler",
    async handle(integrationEvent: UserProfileUpdatedIntegrationEvent): Promise<void> {
      await db.runInTransaction(async (tx) => {
        const existing = await tx.getCustomer(integrationEvent.userId);
        if (!existing) {
          return;
        }
        existing.updateName(integrationEvent.firstName, integrationEvent.lastName);
        await tx.updateCustomer(existing);
      });
    },
  };
}
