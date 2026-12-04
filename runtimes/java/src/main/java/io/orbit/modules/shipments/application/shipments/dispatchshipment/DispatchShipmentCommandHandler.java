package io.orbit.modules.shipments.application.shipments.dispatchshipment;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.ValidationSupport;
import io.orbit.common.domain.Result;
import io.orbit.common.domain.ValidationDomainError;
import io.orbit.modules.shipments.domain.abstractions.IShipmentsUnitOfWork;
import io.orbit.modules.shipments.domain.shipments.IShipmentRepository;
import io.orbit.modules.shipments.domain.shipments.Shipment;
import io.orbit.modules.shipments.domain.shipments.ShipmentErrors;
import java.util.Optional;

public final class DispatchShipmentCommandHandler implements ICommandHandler<DispatchShipmentCommand, Void> {
    private final IShipmentRepository shipmentRepo;
    private final IDateTimeProvider clock;
    private final IShipmentsUnitOfWork uow;

    public DispatchShipmentCommandHandler(
            IShipmentRepository shipmentRepo,
            IDateTimeProvider clock,
            IShipmentsUnitOfWork uow) {
        this.shipmentRepo = shipmentRepo;
        this.clock = clock;
        this.uow = uow;
    }

    @Override
    public Result<Void> handle(DispatchShipmentCommand cmd) {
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
}
