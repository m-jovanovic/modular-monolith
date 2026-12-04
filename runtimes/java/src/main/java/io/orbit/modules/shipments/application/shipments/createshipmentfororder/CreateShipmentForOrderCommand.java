package io.orbit.modules.shipments.application.shipments.createshipmentfororder;

import io.orbit.common.application.ICommand;
import io.orbit.modules.shipments.domain.shipments.ShipmentItemInput;
import java.util.List;
import java.util.UUID;

public record CreateShipmentForOrderCommand(
        UUID orderId,
        UUID customerId,
        String orderNumber,
        String recipientName,
        String shippingStreet,
        String shippingCity,
        String shippingCountry,
        String shippingPostalCode,
        List<ShipmentItemInput> items) implements ICommand<UUID> {
}
