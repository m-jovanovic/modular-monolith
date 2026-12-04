package io.orbit.modules.users.infrastructure.database;

import io.orbit.modules.users.domain.abstractions.IUsersUnitOfWork;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionTemplate;

public final class UsersUnitOfWork implements IUsersUnitOfWork {
    private final TransactionTemplate transactionTemplate;

    public UsersUnitOfWork(TransactionTemplate transactionTemplate) {
        this.transactionTemplate = transactionTemplate;
    }

    @Override
    public <T> T inTransaction(Supplier<T> action) {
        return transactionTemplate.execute(status -> action.get());
    }
}
