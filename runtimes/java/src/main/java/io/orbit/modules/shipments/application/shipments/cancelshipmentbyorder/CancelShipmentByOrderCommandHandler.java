package io.orbit.modules.shipments.application.shipments.cancelshipmentbyorder;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.domain.Result;
import io.orbit.modules.shipments.domain.abstractions.IShipmentsUnitOfWork;
import io.orbit.modules.shipments.domain.shipments.IShipmentRepository;
import io.orbit.modules.shipments.domain.shipments.Shipment;
import java.util.Optional;

public final class CancelShipmentByOrderCommandHandler implements ICommandHandler<CancelShipmentByOrderCommand, Void> {
    private final IShipmentRepository shipmentRepo;
    private final IDateTimeProvider clock;
    private final IShipmentsUnitOfWork uow;

    public CancelShipmentByOrderCommandHandler(
            IShipmentRepository shipmentRepo,
            IDateTimeProvider clock,
            IShipmentsUnitOfWork uow) {
        this.shipmentRepo = shipmentRepo;
        this.clock = clock;
        this.uow = uow;
    }

    @Override
    public Result<Void> handle(CancelShipmentByOrderCommand cmd) {
        return uow.inTransaction(() -> {
            shipmentRepo.lockOrder(cmd.orderId());
            shipmentRepo.recordCancellation(cmd.orderId());
            Optional<Shipment> opt = shipmentRepo.getByOrderId(cmd.orderId());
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
}
