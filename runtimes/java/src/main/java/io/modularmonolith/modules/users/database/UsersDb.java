package io.modularmonolith.modules.users.database;

import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionTemplate;

public final class UsersDb {
    private final TransactionTemplate transactionTemplate;

    public UsersDb(TransactionTemplate transactionTemplate) {
        this.transactionTemplate = transactionTemplate;
    }
    public <T> T inTransaction(Supplier<T> action) {
        return transactionTemplate.execute(status -> action.get());
    }
}
