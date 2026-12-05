package io.modularmonolith.modules.catalog.database;

import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionTemplate;

public final class CatalogDb {
    private final TransactionTemplate transactionTemplate;

    public CatalogDb(TransactionTemplate transactionTemplate) {
        this.transactionTemplate = transactionTemplate;
    }
    public <T> T inTransaction(Supplier<T> action) {
        return transactionTemplate.execute(status -> action.get());
    }
}
