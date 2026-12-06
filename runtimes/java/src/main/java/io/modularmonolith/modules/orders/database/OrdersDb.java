package io.modularmonolith.modules.orders.database;

import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionTemplate;

public final class OrdersDb {
    private final TransactionTemplate transactionTemplate;

    public OrdersDb(TransactionTemplate transactionTemplate) {
        this.transactionTemplate = transactionTemplate;
    }
    public <T> T inTransaction(Supplier<T> action) {
        return transactionTemplate.execute(status -> action.get());
    }
}
