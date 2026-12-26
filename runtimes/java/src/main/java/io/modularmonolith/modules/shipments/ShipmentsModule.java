package io.modularmonolith.modules.shipments;

import io.modularmonolith.common.Clock;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.eventbus.IEventBus;
import io.modularmonolith.common.outbox.IDomainEventHandler;
import io.modularmonolith.modules.shipments.database.ShipmentsDb;
import io.modularmonolith.modules.shipments.features.CancelShipmentByOrder.CancelShipmentByOrderCommand;
import io.modularmonolith.modules.shipments.features.CancelShipmentByOrder.CancelShipmentByOrderCommandHandler;
import io.modularmonolith.modules.shipments.features.CancelShipmentByOrder.OrderCancellationAcceptedDomainEventHandler;
import io.modularmonolith.modules.shipments.features.ConfirmShipmentDelivery.ShipmentDeliveredDomainEventHandler;
import io.modularmonolith.modules.shipments.features.CreateShipmentForOrder.CreateShipmentForOrderCommand;
import io.modularmonolith.modules.shipments.features.CreateShipmentForOrder.CreateShipmentForOrderCommandHandler;
import io.modularmonolith.modules.shipments.features.DispatchShipment.ShipmentDispatchedDomainEventHandler;
import io.modularmonolith.modules.shipments.features.StartShipmentPicking.ShipmentFulfilmentStartedDomainEventHandler;
import io.modularmonolith.modules.shipments.features.StartShipmentPicking.StartShipmentPickingCommand;
import io.modularmonolith.modules.shipments.features.StartShipmentPicking.StartShipmentPickingCommandHandler;
import java.util.List;
import java.util.UUID;

public final class ShipmentsModule {
    private final CreateShipmentForOrderCommandHandler createShipmentHandler;
    private final StartShipmentPickingCommandHandler startPickingHandler;
    private final CancelShipmentByOrderCommandHandler cancelByOrderHandler;

    public ShipmentsModule(
            StartShipmentPickingCommandHandler startPickingHandler,
            Clock clock,
            ShipmentsDb uow) {
        this.createShipmentHandler = new CreateShipmentForOrderCommandHandler(clock, uow);
        this.startPickingHandler = startPickingHandler;
        this.cancelByOrderHandler = new CancelShipmentByOrderCommandHandler(clock, uow);
    }

    public Result<UUID> createShipmentForOrder(CreateShipmentForOrderCommand cmd) {
        return createShipmentHandler.handle(cmd);
    }

    public Result<Void> startPicking(UUID shipmentId) {
        return startPickingHandler.handle(new StartShipmentPickingCommand(shipmentId));
    }

    public Result<Void> cancelByOrder(CancelShipmentByOrderCommand command) {
        return cancelByOrderHandler.handle(command);
    }

    public static List<IDomainEventHandler<?>> domainEventHandlers(IEventBus eventBus) {
        return List.of(
                new ShipmentFulfilmentStartedDomainEventHandler(eventBus),
                new ShipmentDispatchedDomainEventHandler(eventBus),
                new ShipmentDeliveredDomainEventHandler(eventBus),
                new OrderCancellationAcceptedDomainEventHandler(eventBus));
    }
}
