package io.orbit.modules.shipments.application.shipments.getshipmentbyid;

import io.orbit.modules.shipments.application.abstractions.ShipmentItemRow;
import java.util.UUID;

public record ShipmentItemResponse(
        UUID id,
        UUID productId,
        String sku,
        String productName,
        int quantity) {

    public static ShipmentItemResponse fromRow(ShipmentItemRow row) {
        return new ShipmentItemResponse(row.id(), row.productId(), row.sku(), row.productName(), row.quantity());
    }
}
