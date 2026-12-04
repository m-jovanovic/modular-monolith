package io.orbit.modules.shipments.application;

import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.IDomainEventHandler;
import io.orbit.common.application.IEventBus;
import io.orbit.common.domain.Result;
import io.orbit.modules.shipments.application.abstractions.IShipmentsReadQueries;
import io.orbit.modules.shipments.application.shipments.cancelshipmentbyorder.CancelShipmentByOrderCommand;
import io.orbit.modules.shipments.application.shipments.cancelshipmentbyorder.CancelShipmentByOrderCommandHandler;
import io.orbit.modules.shipments.application.shipments.confirmshipmentdelivery.ConfirmShipmentDeliveryCommand;
import io.orbit.modules.shipments.application.shipments.confirmshipmentdelivery.ConfirmShipmentDeliveryCommandHandler;
import io.orbit.modules.shipments.application.shipments.confirmshipmentdelivery.ShipmentDeliveredDomainEventHandler;
import io.orbit.modules.shipments.application.shipments.createshipmentfororder.CreateShipmentForOrderCommand;
import io.orbit.modules.shipments.application.shipments.createshipmentfororder.CreateShipmentForOrderCommandHandler;
import io.orbit.modules.shipments.application.shipments.dispatchshipment.DispatchShipmentCommand;
import io.orbit.modules.shipments.application.shipments.dispatchshipment.DispatchShipmentCommandHandler;
import io.orbit.modules.shipments.application.shipments.dispatchshipment.ShipmentDispatchedDomainEventHandler;
import io.orbit.modules.shipments.application.shipments.getshipmentbyid.GetShipmentByIdQuery;
import io.orbit.modules.shipments.application.shipments.getshipmentbyid.GetShipmentByIdQueryHandler;
import io.orbit.modules.shipments.application.shipments.getshipmentbyid.ShipmentResponse;
import io.orbit.modules.shipments.application.shipments.getshipments.GetShipmentsQuery;
import io.orbit.modules.shipments.application.shipments.getshipments.GetShipmentsQueryHandler;
import io.orbit.modules.shipments.application.shipments.markshipmentpacked.MarkShipmentPackedCommand;
import io.orbit.modules.shipments.application.shipments.markshipmentpacked.MarkShipmentPackedCommandHandler;
import io.orbit.modules.shipments.application.shipments.startshipmentpicking.StartShipmentPickingCommand;
import io.orbit.modules.shipments.application.shipments.startshipmentpicking.StartShipmentPickingCommandHandler;
import io.orbit.modules.shipments.domain.abstractions.IShipmentsUnitOfWork;
import io.orbit.modules.shipments.domain.shipments.IShipmentRepository;
import java.util.List;
import java.util.UUID;

public final class ShipmentsApplicationFacade {
    private final CreateShipmentForOrderCommandHandler createShipmentHandler;
    private final StartShipmentPickingCommandHandler startPickingHandler;
    private final MarkShipmentPackedCommandHandler markPackedHandler;
    private final DispatchShipmentCommandHandler dispatchHandler;
    private final ConfirmShipmentDeliveryCommandHandler confirmDeliveryHandler;
    private final CancelShipmentByOrderCommandHandler cancelByOrderHandler;
    private final GetShipmentsQueryHandler getShipmentsHandler;
    private final GetShipmentByIdQueryHandler getShipmentByIdHandler;

    public ShipmentsApplicationFacade(
            IShipmentRepository shipmentRepo,
            IShipmentsReadQueries readQueries,
            IDateTimeProvider clock,
            IShipmentsUnitOfWork uow) {
        this.createShipmentHandler = new CreateShipmentForOrderCommandHandler(shipmentRepo, clock, uow);
        this.startPickingHandler = new StartShipmentPickingCommandHandler(shipmentRepo, clock, uow);
        this.markPackedHandler = new MarkShipmentPackedCommandHandler(shipmentRepo, clock, uow);
        this.dispatchHandler = new DispatchShipmentCommandHandler(shipmentRepo, clock, uow);
        this.confirmDeliveryHandler = new ConfirmShipmentDeliveryCommandHandler(shipmentRepo, clock, uow);
        this.cancelByOrderHandler = new CancelShipmentByOrderCommandHandler(shipmentRepo, clock, uow);
        this.getShipmentsHandler = new GetShipmentsQueryHandler(readQueries);
        this.getShipmentByIdHandler = new GetShipmentByIdQueryHandler(readQueries);
    }

    public Result<UUID> createShipmentForOrder(CreateShipmentForOrderCommand cmd) {
        return createShipmentHandler.handle(cmd);
    }

    public Result<Void> startPicking(UUID shipmentId) {
        return startPickingHandler.handle(new StartShipmentPickingCommand(shipmentId));
    }

    public Result<Void> markPacked(UUID shipmentId) {
        return markPackedHandler.handle(new MarkShipmentPackedCommand(shipmentId));
    }

    public Result<Void> dispatch(DispatchShipmentCommand cmd) {
        return dispatchHandler.handle(cmd);
    }

    public Result<Void> confirmDelivery(UUID shipmentId) {
        return confirmDeliveryHandler.handle(new ConfirmShipmentDeliveryCommand(shipmentId));
    }

    public Result<Void> cancelByOrder(UUID orderId) {
        return cancelByOrderHandler.handle(new CancelShipmentByOrderCommand(orderId));
    }

    public Result<List<ShipmentResponse>> getShipments(String status) {
        return getShipments(status, null);
    }

    public Result<List<ShipmentResponse>> getShipments(String status, UUID customerId) {
        return getShipmentsHandler.handle(new GetShipmentsQuery(status, customerId));
    }

    public Result<ShipmentResponse> getShipmentById(UUID shipmentId) {
        return getShipmentById(shipmentId, null);
    }

    public Result<ShipmentResponse> getShipmentById(UUID shipmentId, UUID customerId) {
        return getShipmentByIdHandler.handle(new GetShipmentByIdQuery(shipmentId, customerId));
    }

    public static List<IDomainEventHandler<?>> domainEventHandlers(IEventBus eventBus) {
        return List.of(
                new ShipmentDispatchedDomainEventHandler(eventBus),
                new ShipmentDeliveredDomainEventHandler(eventBus));
    }
}
