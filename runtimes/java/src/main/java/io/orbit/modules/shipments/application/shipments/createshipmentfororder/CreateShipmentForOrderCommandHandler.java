package io.orbit.modules.shipments.application.shipments.createshipmentfororder;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.domain.Result;
import io.orbit.modules.shipments.domain.abstractions.IShipmentsUnitOfWork;
import io.orbit.modules.shipments.domain.shipments.IShipmentRepository;
import io.orbit.modules.shipments.domain.shipments.Shipment;
import java.util.Optional;
import java.util.UUID;

public final class CreateShipmentForOrderCommandHandler implements ICommandHandler<CreateShipmentForOrderCommand, UUID> {
    private final IShipmentRepository shipmentRepo;
    private final IDateTimeProvider clock;
    private final IShipmentsUnitOfWork uow;

    public CreateShipmentForOrderCommandHandler(
            IShipmentRepository shipmentRepo,
            IDateTimeProvider clock,
            IShipmentsUnitOfWork uow) {
        this.shipmentRepo = shipmentRepo;
        this.clock = clock;
        this.uow = uow;
    }

    @Override
    public Result<UUID> handle(CreateShipmentForOrderCommand cmd) {
        return uow.inTransaction(() -> {
            shipmentRepo.lockOrder(cmd.orderId());
            if (shipmentRepo.isCancelled(cmd.orderId())) {
                return Result.success(null);
            }
            Optional<Shipment> existing = shipmentRepo.getByOrderId(cmd.orderId());
            if (existing.isPresent()) {
                return Result.success(existing.get().id());
            }
            Shipment s = Shipment.create(
                    cmd.orderId(), cmd.orderNumber(), cmd.recipientName(),
                    cmd.shippingStreet(), cmd.shippingCity(), cmd.shippingCountry(), cmd.shippingPostalCode(),
                    cmd.items(), clock.utcNow());
            shipmentRepo.insert(s, cmd.customerId());
            return Result.success(s.id());
        });
    }
}
