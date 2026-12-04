package io.orbit.modules.inventory.domain.abstractions;

import java.util.function.Supplier;

public interface IInventoryUnitOfWork {
    <T> T inTransaction(Supplier<T> action);
}
