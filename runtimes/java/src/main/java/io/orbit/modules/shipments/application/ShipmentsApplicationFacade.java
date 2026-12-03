package io.orbit.modules.shipments.application;

import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.IDomainEventHandler;
import io.orbit.common.application.IEventBus;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.application.OrbitException;
import io.orbit.common.application.ValidationSupport;
import io.orbit.common.domain.Result;
import io.orbit.common.domain.ValidationDomainError;
import io.orbit.modules.inventory.integrationevents.OrderStockReservedIntegrationEvent;
import io.orbit.modules.orders.integrationevents.OrderCancelledIntegrationEvent;
import io.orbit.modules.shipments.application.ShipmentsContracts.CreateShipmentForOrderCommand;
import io.orbit.modules.shipments.application.ShipmentsContracts.DispatchShipmentCommand;
import io.orbit.modules.shipments.application.ShipmentsContracts.IShipmentsReadQueries;
import io.orbit.modules.shipments.application.ShipmentsContracts.ShipmentResponse;
import io.orbit.modules.shipments.domain.Shipment;
import io.orbit.modules.shipments.domain.ShipmentsDomainTypes.IShipmentRepository;
import io.orbit.modules.shipments.domain.ShipmentsDomainTypes.IShipmentsUnitOfWork;
import io.orbit.modules.shipments.domain.ShipmentsDomainTypes.ShipmentDeliveredDomainEvent;
import io.orbit.modules.shipments.domain.ShipmentsDomainTypes.ShipmentDispatchedDomainEvent;
import io.orbit.modules.shipments.domain.ShipmentsDomainTypes.ShipmentErrors;
import io.orbit.modules.shipments.domain.ShipmentsDomainTypes.ShipmentItemInput;
import io.orbit.modules.shipments.integrationevents.ShipmentDeliveredIntegrationEvent;
import io.orbit.modules.shipments.integrationevents.ShipmentDispatchedIntegrationEvent;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public final class ShipmentsApplicationFacade {
    private final IShipmentRepository shipmentRepo;
    private final IShipmentsReadQueries readQueries;
    private final IDateTimeProvider clock;
    private final IShipmentsUnitOfWork uow;

    public ShipmentsApplicationFacade(
            IShipmentRepository shipmentRepo,
            IShipmentsReadQueries readQueries,
            IDateTimeProvider clock,
            IShipmentsUnitOfWork uow) {
        this.shipmentRepo = shipmentRepo;
        this.readQueries = readQueries;
        this.clock = clock;
        this.uow = uow;
    }

    public Result<UUID> createShipmentForOrder(CreateShipmentForOrderCommand cmd) {
        return uow.inTransaction(() -> {
            Optional<Shipment> existing = shipmentRepo.getByOrderId(cmd.orderId());
            if (existing.isPresent()) {
                return Result.success(existing.get().id());
            }
            Shipment s = Shipment.create(
                    cmd.orderId(), cmd.orderNumber(), cmd.recipientName(),
                    cmd.shippingStreet(), cmd.shippingCity(), cmd.shippingCountry(), cmd.shippingPostalCode(),
                    cmd.items(), clock.utcNow());
            shipmentRepo.insert(s);
            return Result.success(s.id());
        });
    }

    public Result<Void> startPicking(UUID shipmentId) {
        Optional<ValidationDomainError> err = ValidationSupport.create()
                .notEmptyUuid("ShipmentId", shipmentId).build();
        if (err.isPresent()) {
            return Result.failure(err.get());
        }
        return uow.inTransaction(() -> {
            Optional<Shipment> opt = shipmentRepo.getById(shipmentId);
            if (opt.isEmpty()) {
                return Result.failure(ShipmentErrors.notFound(shipmentId));
            }
            Shipment s = opt.get();
            Result<Void> r = s.startPicking(clock.utcNow());
            if (r.isFailure()) {
                return r;
            }
            shipmentRepo.update(s);
            return Result.success();
        });
    }

    public Result<Void> markPacked(UUID shipmentId) {
        Optional<ValidationDomainError> err = ValidationSupport.create()
                .notEmptyUuid("ShipmentId", shipmentId).build();
        if (err.isPresent()) {
            return Result.failure(err.get());
        }
        return uow.inTransaction(() -> {
            Optional<Shipment> opt = shipmentRepo.getById(shipmentId);
            if (opt.isEmpty()) {
                return Result.failure(ShipmentErrors.notFound(shipmentId));
            }
            Shipment s = opt.get();
            Result<Void> r = s.markPacked(clock.utcNow());
            if (r.isFailure()) {
                return r;
            }
            shipmentRepo.update(s);
            return Result.success();
        });
    }

    public Result<Void> dispatch(DispatchShipmentCommand cmd) {
        Optional<ValidationDomainError> err = ValidationSupport.create()
                .notEmptyUuid("ShipmentId", cmd.shipmentId())
                .notBlank("Carrier", cmd.carrier()).maxLength("Carrier", cmd.carrier(), 80)
                .maxLength("TrackingCode", cmd.trackingCode(), 80)
                .build();
        if (err.isPresent()) {
            return Result.failure(err.get());
        }
        return uow.inTransaction(() -> {
            Optional<Shipment> opt = shipmentRepo.getById(cmd.shipmentId());
            if (opt.isEmpty()) {
                return Result.failure(ShipmentErrors.notFound(cmd.shipmentId()));
            }
            Shipment s = opt.get();
            Result<Void> r = s.dispatch(cmd.carrier(), cmd.trackingCode(), clock.utcNow());
            if (r.isFailure()) {
                return r;
            }
            shipmentRepo.update(s);
            return Result.success();
        });
    }

    public Result<Void> confirmDelivery(UUID shipmentId) {
        Optional<ValidationDomainError> err = ValidationSupport.create()
                .notEmptyUuid("ShipmentId", shipmentId).build();
        if (err.isPresent()) {
            return Result.failure(err.get());
        }
        return uow.inTransaction(() -> {
            Optional<Shipment> opt = shipmentRepo.getById(shipmentId);
            if (opt.isEmpty()) {
                return Result.failure(ShipmentErrors.notFound(shipmentId));
            }
            Shipment s = opt.get();
            Result<Void> r = s.confirmDelivery(clock.utcNow());
            if (r.isFailure()) {
                return r;
            }
            shipmentRepo.update(s);
            return Result.success();
        });
    }

    public Result<Void> cancelByOrder(UUID orderId) {
        return uow.inTransaction(() -> {
            Optional<Shipment> opt = shipmentRepo.getByOrderId(orderId);
            if (opt.isEmpty()) {
                return Result.success();
            }
            Shipment s = opt.get();
            Result<Void> r = s.cancelBeforeDispatch(clock.utcNow());
            if (r.isSuccess()) {
                shipmentRepo.update(s);
            }
            return Result.success();
        });
    }

    public Result<List<ShipmentResponse>> getShipments(String status) {
        String clean = (status == null || status.isBlank()) ? null : status.trim();
        return Result.success(readQueries.findShipments(clean));
    }

    public Result<ShipmentResponse> getShipmentById(UUID shipmentId) {
        return readQueries.findShipmentById(shipmentId)
                .map(Result::success)
                .orElseGet(() -> Result.failure(ShipmentErrors.notFound(shipmentId)));
    }

    public static List<IDomainEventHandler<?>> domainHandlers(IEventBus bus) {
        IDomainEventHandler<ShipmentDispatchedDomainEvent> onDispatched = new IDomainEventHandler<>() {
            @Override
            public Class<ShipmentDispatchedDomainEvent> eventType() {
                return ShipmentDispatchedDomainEvent.class;
            }

            @Override
            public void handle(ShipmentDispatchedDomainEvent ev) {
                bus.publish(new ShipmentDispatchedIntegrationEvent(
                        ev.id(), ev.occurredOnUtc(), ev.shipmentId(), ev.shipmentNumber(),
                        ev.orderId(), ev.carrier(), ev.trackingCode()));
            }
        };

        IDomainEventHandler<ShipmentDeliveredDomainEvent> onDelivered = new IDomainEventHandler<>() {
            @Override
            public Class<ShipmentDeliveredDomainEvent> eventType() {
                return ShipmentDeliveredDomainEvent.class;
            }

            @Override
            public void handle(ShipmentDeliveredDomainEvent ev) {
                bus.publish(new ShipmentDeliveredIntegrationEvent(
                        ev.id(), ev.occurredOnUtc(), ev.shipmentId(), ev.shipmentNumber(),
                        ev.orderId(), ev.deliveredAtUtc()));
            }
        };

        return List.of(onDispatched, onDelivered);
    }

    public static final class OrderStockReservedHandler implements IIntegrationEventHandler<OrderStockReservedIntegrationEvent> {
        private final ShipmentsApplicationFacade facade;

        public OrderStockReservedHandler(ShipmentsApplicationFacade facade) {
            this.facade = facade;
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
            Result<UUID> r = facade.createShipmentForOrder(new CreateShipmentForOrderCommand(
                    ev.orderId(), ev.orderNumber(), ev.recipientName(),
                    ev.shippingStreet(), ev.shippingCity(), ev.shippingCountry(), ev.shippingPostalCode(), items));
            if (r.isFailure()) {
                throw new OrbitException("CreateShipmentForOrderCommand", r.error());
            }
        }
    }

    public static final class OrderCancelledHandler implements IIntegrationEventHandler<OrderCancelledIntegrationEvent> {
        private final ShipmentsApplicationFacade facade;

        public OrderCancelledHandler(ShipmentsApplicationFacade facade) {
            this.facade = facade;
        }

        @Override
        public Class<OrderCancelledIntegrationEvent> eventType() {
            return OrderCancelledIntegrationEvent.class;
        }

        @Override
        public void handle(OrderCancelledIntegrationEvent ev) {
            Result<Void> r = facade.cancelByOrder(ev.orderId());
            if (r.isFailure()) {
                throw new OrbitException("CancelShipmentByOrderCommand", r.error());
            }
        }
    }
}
