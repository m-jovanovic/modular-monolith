package io.orbit.modules.orders.infrastructure.database;

import io.orbit.modules.orders.domain.abstractions.IOrdersUnitOfWork;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionTemplate;

public final class OrdersUnitOfWork implements IOrdersUnitOfWork {
    private final TransactionTemplate transactionTemplate;

    public OrdersUnitOfWork(TransactionTemplate transactionTemplate) {
        this.transactionTemplate = transactionTemplate;
    }

    @Override
    public <T> T inTransaction(Supplier<T> action) {
        return transactionTemplate.execute(status -> action.get());
    }
}
