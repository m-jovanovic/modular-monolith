package io.orbit.modules.shipments.application.shipments.getshipmentbyid;

import io.orbit.common.application.IQueryHandler;
import io.orbit.common.domain.Result;
import io.orbit.modules.shipments.application.abstractions.IShipmentsReadQueries;
import io.orbit.modules.shipments.domain.shipments.ShipmentErrors;

public final class GetShipmentByIdQueryHandler implements IQueryHandler<GetShipmentByIdQuery, ShipmentResponse> {
    private final IShipmentsReadQueries readQueries;

    public GetShipmentByIdQueryHandler(IShipmentsReadQueries readQueries) {
        this.readQueries = readQueries;
    }

    @Override
    public Result<ShipmentResponse> handle(GetShipmentByIdQuery query) {
        return readQueries.findShipmentById(query.shipmentId(), query.customerId())
                .map(row -> Result.success(ShipmentResponse.fromRow(row)))
                .orElseGet(() -> Result.failure(ShipmentErrors.notFound(query.shipmentId())));
    }
}
