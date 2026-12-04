package io.orbit.modules.catalog.infrastructure.database;

import io.orbit.modules.catalog.domain.abstractions.ICatalogUnitOfWork;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionTemplate;

public final class CatalogUnitOfWork implements ICatalogUnitOfWork {
    private final TransactionTemplate transactionTemplate;

    public CatalogUnitOfWork(TransactionTemplate transactionTemplate) {
        this.transactionTemplate = transactionTemplate;
    }

    @Override
    public <T> T inTransaction(Supplier<T> action) {
        return transactionTemplate.execute(status -> action.get());
    }
}
