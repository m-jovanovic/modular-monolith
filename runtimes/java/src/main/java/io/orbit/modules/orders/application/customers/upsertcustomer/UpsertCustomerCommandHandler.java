package io.orbit.modules.orders.application.customers.upsertcustomer;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.domain.Result;
import io.orbit.modules.orders.domain.abstractions.IOrdersUnitOfWork;
import io.orbit.modules.orders.domain.customers.Customer;
import io.orbit.modules.orders.domain.customers.ICustomerRepository;
import java.util.Optional;

public final class UpsertCustomerCommandHandler implements ICommandHandler<UpsertCustomerCommand, Void> {
    private final ICustomerRepository customerRepo;
    private final IDateTimeProvider clock;
    private final IOrdersUnitOfWork uow;

    public UpsertCustomerCommandHandler(
            ICustomerRepository customerRepo,
            IDateTimeProvider clock,
            IOrdersUnitOfWork uow) {
        this.customerRepo = customerRepo;
        this.clock = clock;
        this.uow = uow;
    }

    @Override
    public Result<Void> handle(UpsertCustomerCommand cmd) {
        return uow.inTransaction(() -> {
            Optional<Customer> opt = customerRepo.getCustomerById(cmd.customerId());
            if (opt.isEmpty()) {
                Customer created = Customer.create(
                        cmd.customerId(), cmd.email(), cmd.firstName(), cmd.lastName(), clock.utcNow());
                customerRepo.insert(created);
            } else {
                Customer existing = opt.get();
                existing.updateName(cmd.firstName(), cmd.lastName());
                customerRepo.update(existing);
            }
            return Result.success();
        });
    }
}
