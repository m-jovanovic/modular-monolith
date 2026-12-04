package io.orbit.modules.inventory.infrastructure.database;

import io.orbit.modules.inventory.domain.abstractions.IInventoryUnitOfWork;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionTemplate;

public final class InventoryUnitOfWork implements IInventoryUnitOfWork {
    private final TransactionTemplate transactionTemplate;

    public InventoryUnitOfWork(TransactionTemplate transactionTemplate) {
        this.transactionTemplate = transactionTemplate;
    }

    @Override
    public <T> T inTransaction(Supplier<T> action) {
        return transactionTemplate.execute(status -> action.get());
    }
}
