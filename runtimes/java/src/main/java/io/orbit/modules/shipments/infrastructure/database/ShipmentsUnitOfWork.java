package io.orbit.modules.shipments.infrastructure.database;

import io.orbit.modules.shipments.domain.abstractions.IShipmentsUnitOfWork;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionTemplate;

public final class ShipmentsUnitOfWork implements IShipmentsUnitOfWork {
    private final TransactionTemplate transactionTemplate;

    public ShipmentsUnitOfWork(TransactionTemplate transactionTemplate) {
        this.transactionTemplate = transactionTemplate;
    }

    @Override
    public <T> T inTransaction(Supplier<T> action) {
        return transactionTemplate.execute(status -> action.get());
    }
}
