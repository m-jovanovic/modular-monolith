package io.orbit.modules.orders.application.customers.updatecustomerprofile;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.domain.Result;
import io.orbit.modules.orders.domain.abstractions.IOrdersUnitOfWork;
import io.orbit.modules.orders.domain.customers.ICustomerRepository;

public final class UpdateCustomerProfileCommandHandler implements ICommandHandler<UpdateCustomerProfileCommand, Void> {
    private final ICustomerRepository customerRepo;
    private final IOrdersUnitOfWork uow;

    public UpdateCustomerProfileCommandHandler(ICustomerRepository customerRepo, IOrdersUnitOfWork uow) {
        this.customerRepo = customerRepo;
        this.uow = uow;
    }

    @Override
    public Result<Void> handle(UpdateCustomerProfileCommand cmd) {
        return uow.inTransaction(() -> {
            customerRepo.getCustomerById(cmd.customerId()).ifPresent(c -> {
                c.updateName(cmd.firstName(), cmd.lastName());
                customerRepo.update(c);
            });
            return Result.success();
        });
    }
}
