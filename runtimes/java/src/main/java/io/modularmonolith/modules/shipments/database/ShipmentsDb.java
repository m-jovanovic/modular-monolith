package io.modularmonolith.modules.shipments.database;

import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionTemplate;

public final class ShipmentsDb {
    private final TransactionTemplate transactionTemplate;

    public ShipmentsDb(TransactionTemplate transactionTemplate) {
        this.transactionTemplate = transactionTemplate;
    }
    public <T> T inTransaction(Supplier<T> action) {
        return transactionTemplate.execute(status -> action.get());
    }
}
