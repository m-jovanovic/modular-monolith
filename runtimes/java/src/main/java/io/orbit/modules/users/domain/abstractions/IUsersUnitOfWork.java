package io.orbit.modules.users.domain.abstractions;

import java.util.function.Supplier;

public interface IUsersUnitOfWork {
    <T> T inTransaction(Supplier<T> action);
}
