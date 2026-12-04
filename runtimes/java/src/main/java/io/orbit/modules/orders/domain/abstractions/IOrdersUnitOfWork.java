package io.orbit.modules.orders.domain.abstractions;

import java.util.function.Supplier;

public interface IOrdersUnitOfWork {
    <T> T inTransaction(Supplier<T> action);
}
