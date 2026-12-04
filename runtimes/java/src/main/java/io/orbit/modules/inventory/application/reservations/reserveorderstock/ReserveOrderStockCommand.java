package io.orbit.modules.inventory.application.reservations.reserveorderstock;

import io.orbit.common.application.ICommand;
import java.util.List;
import java.util.UUID;

public record ReserveOrderStockCommand(
        UUID orderId,
        UUID customerId,
        String orderNumber,
        String recipientName,
        String shippingStreet,
        String shippingCity,
        String shippingCountry,
        String shippingPostalCode,
        List<ReserveOrderStockLine> lines) implements ICommand<Void> {
}
