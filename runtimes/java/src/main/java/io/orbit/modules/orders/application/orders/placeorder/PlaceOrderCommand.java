package io.orbit.modules.orders.application.orders.placeorder;

import io.orbit.common.application.ICommand;
import java.util.List;
import java.util.UUID;

public record PlaceOrderCommand(
        UUID customerId,
        String fallbackEmail,
        String recipientName,
        String shippingStreet,
        String shippingCity,
        String shippingCountry,
        String shippingPostalCode,
        List<PlaceOrderLineRequest> items) implements ICommand<UUID> {
}
