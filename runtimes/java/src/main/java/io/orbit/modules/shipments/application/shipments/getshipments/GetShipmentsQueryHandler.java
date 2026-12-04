package io.orbit.modules.shipments.application.shipments.getshipments;

import io.orbit.common.application.IQueryHandler;
import io.orbit.common.domain.Result;
import io.orbit.modules.shipments.application.abstractions.IShipmentsReadQueries;
import io.orbit.modules.shipments.application.shipments.getshipmentbyid.ShipmentResponse;
import java.util.List;

public final class GetShipmentsQueryHandler implements IQueryHandler<GetShipmentsQuery, List<ShipmentResponse>> {
    private final IShipmentsReadQueries readQueries;

    public GetShipmentsQueryHandler(IShipmentsReadQueries readQueries) {
        this.readQueries = readQueries;
    }

    @Override
    public Result<List<ShipmentResponse>> handle(GetShipmentsQuery query) {
        String clean = (query.status() == null || query.status().isBlank()) ? null : query.status().trim();
        return Result.success(readQueries.findShipments(clean, query.customerId()).stream()
                .map(ShipmentResponse::fromRow)
                .toList());
    }
}
