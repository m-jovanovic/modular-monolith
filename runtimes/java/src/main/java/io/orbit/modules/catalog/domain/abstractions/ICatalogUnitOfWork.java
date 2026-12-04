package io.orbit.modules.catalog.domain.abstractions;

import java.util.function.Supplier;

public interface ICatalogUnitOfWork {
    <T> T inTransaction(Supplier<T> action);
}
