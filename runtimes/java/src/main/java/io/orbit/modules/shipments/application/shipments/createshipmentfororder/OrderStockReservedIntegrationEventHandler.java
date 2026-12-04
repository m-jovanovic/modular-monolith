package io.orbit.modules.shipments.application.shipments.createshipmentfororder;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.application.OrbitException;
import io.orbit.common.domain.Result;
import io.orbit.modules.inventory.integrationevents.OrderStockReservedIntegrationEvent;
import io.orbit.modules.shipments.domain.shipments.ShipmentItemInput;
import java.util.List;
import java.util.UUID;

public final class OrderStockReservedIntegrationEventHandler
        implements IIntegrationEventHandler<OrderStockReservedIntegrationEvent> {
    private final ICommandHandler<CreateShipmentForOrderCommand, UUID> handler;

    public OrderStockReservedIntegrationEventHandler(ICommandHandler<CreateShipmentForOrderCommand, UUID> handler) {
        this.handler = handler;
    }

    @Override
    public Class<OrderStockReservedIntegrationEvent> eventType() {
        return OrderStockReservedIntegrationEvent.class;
    }

    @Override
    public void handle(OrderStockReservedIntegrationEvent ev) {
        List<ShipmentItemInput> items = ev.reservedItems().stream()
                .map(i -> new ShipmentItemInput(i.productId(), i.sku(), i.productName(), i.quantity()))
                .toList();
        Result<UUID> r = handler.handle(new CreateShipmentForOrderCommand(
                ev.orderId(), ev.customerId(), ev.orderNumber(), ev.recipientName(),
                ev.shippingStreet(), ev.shippingCity(), ev.shippingCountry(), ev.shippingPostalCode(), items));
        if (r.isFailure()) {
            throw new OrbitException("CreateShipmentForOrderCommand", r.error());
        }
    }
}
