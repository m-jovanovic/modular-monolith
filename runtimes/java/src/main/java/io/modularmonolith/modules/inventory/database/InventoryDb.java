package io.modularmonolith.modules.inventory.database;

import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionTemplate;

public final class InventoryDb {
    private final TransactionTemplate transactionTemplate;

    public InventoryDb(TransactionTemplate transactionTemplate) {
        this.transactionTemplate = transactionTemplate;
    }
    public <T> T inTransaction(Supplier<T> action) {
        return transactionTemplate.execute(status -> action.get());
    }
}
