package io.orbit.modules.shipments.domain.abstractions;

import java.util.function.Supplier;

public interface IShipmentsUnitOfWork {
    <T> T inTransaction(Supplier<T> action);
}
