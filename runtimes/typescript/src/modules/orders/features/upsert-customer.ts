import { OrdersDb } from "../database/orders-db.js";
import { type Clock, type IIntegrationEventHandler, OrbitApplicationError } from "../../../common/application/index.js";
import { Result } from "../../../common/domain/index.js";
import { Customer } from "../domain/index.js";
import type { UserRegisteredIntegrationEvent } from "../../users/contracts/index.js";

export interface UpsertCustomerCommand {
  readonly customerId: string;
  readonly email: string;
  readonly firstName: string;
  readonly lastName: string;
}

export class UpsertCustomerCommandHandler {
  public constructor(
    private readonly deps: {
  db: OrdersDb;
  clock: Clock;
},
  ) {}

  public async handle(command: UpsertCustomerCommand): Promise<Result<void>> {
    return this.deps.db.runInTransaction(async ({ customers }) => {
      const existing = await customers.getById(command.customerId);
      if (!existing) {
        const created = Customer.create({
          id: command.customerId,
          email: command.email,
          firstName: command.firstName,
          lastName: command.lastName,
          createdAtUtc: this.deps.clock.utcNow(),
        });
        await customers.insert(created);
      } else {
        existing.updateName(command.firstName, command.lastName);
        await customers.update(existing);
      }
      return Result.ok();
    });
  }
}

export function createOrdersUserRegisteredIntegrationEventHandler(
  handler: UpsertCustomerCommandHandler,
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
