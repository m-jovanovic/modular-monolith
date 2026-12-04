import type { Clock, CommandHandler } from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { Customer, type OrdersUnitOfWork } from "../../../domain/index.js";
import type { UpsertCustomerCommand } from "./command.js";

export function createUpsertCustomerCommandHandler(deps: {
  unitOfWork: OrdersUnitOfWork;
  clock: Clock;
}): CommandHandler<UpsertCustomerCommand, void> {
  return {
    async handle(command: UpsertCustomerCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async ({ customers }) => {
        const existing = await customers.getById(command.customerId);
        if (!existing) {
          const created = Customer.create({
            id: command.customerId,
            email: command.email,
            firstName: command.firstName,
            lastName: command.lastName,
            createdAtUtc: deps.clock.utcNow(),
          });
          await customers.insert(created);
        } else {
          existing.updateName(command.firstName, command.lastName);
          await customers.update(existing);
        }
        return Result.ok();
      });
    },
  };
}
