package io.orbit.modules.catalog.publicapi;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

public interface ICatalogPublicApi {
    Map<UUID, ProductSnapshot> getActiveProductsByIds(Collection<UUID> productIds);
}
