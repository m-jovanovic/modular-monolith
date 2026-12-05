package io.orbit.modules.shipments.features;

import io.orbit.common.application.ICommand;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.IDomainEventHandler;
import io.orbit.common.application.IEventBus;
import io.orbit.common.application.IRequestAuthenticator;
import io.orbit.common.application.ValidationSupport;
import io.orbit.common.domain.Result;
import io.orbit.common.domain.ValidationDomainError;
import io.orbit.common.presentation.OrbitFunctionalRoutes;
import io.orbit.modules.shipments.contracts.ShipmentDeliveredIntegrationEvent;
import io.orbit.modules.shipments.database.ShipmentRepository;
import io.orbit.modules.shipments.database.ShipmentsDb;
import io.orbit.modules.shipments.domain.shipments.Shipment;
import io.orbit.modules.shipments.domain.shipments.ShipmentDeliveredDomainEvent;
import io.orbit.modules.shipments.domain.shipments.ShipmentErrors;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerResponse;

/** The ConfirmShipmentDelivery use case: its request types, handler, endpoint and event handlers. */
public final class ConfirmShipmentDelivery {
    private ConfirmShipmentDelivery() {
    }

    public static record ConfirmShipmentDeliveryCommand(UUID shipmentId) implements ICommand<Void> {
    }

    public static final class ConfirmShipmentDeliveryCommandHandler {
        private final ShipmentRepository shipmentRepo;
        private final IDateTimeProvider clock;
        private final ShipmentsDb uow;

        public ConfirmShipmentDeliveryCommandHandler(
                ShipmentRepository shipmentRepo,
                IDateTimeProvider clock,
                ShipmentsDb uow) {
            this.shipmentRepo = shipmentRepo;
            this.clock = clock;
            this.uow = uow;
        }
        public Result<Void> handle(ConfirmShipmentDeliveryCommand cmd) {
            Optional<ValidationDomainError> err = ValidationSupport.create()
                    .notEmptyUuid("ShipmentId", cmd.shipmentId()).build();
            if (err.isPresent()) {
                return Result.failure(err.get());
            }
            return uow.inTransaction(() -> {
                Optional<Shipment> opt = shipmentRepo.getById(cmd.shipmentId());
                if (opt.isEmpty()) {
                    return Result.failure(ShipmentErrors.notFound(cmd.shipmentId()));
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
    }

    public static final class ShipmentDeliveredDomainEventHandler implements IDomainEventHandler<ShipmentDeliveredDomainEvent> {
        private final IEventBus eventBus;

        public ShipmentDeliveredDomainEventHandler(IEventBus eventBus) {
            this.eventBus = eventBus;
        }

        @Override
        public Class<ShipmentDeliveredDomainEvent> eventType() {
            return ShipmentDeliveredDomainEvent.class;
        }

        @Override
        public void handle(ShipmentDeliveredDomainEvent ev) {
            eventBus.publish(new ShipmentDeliveredIntegrationEvent(
                    ev.id(), ev.occurredOnUtc(), ev.shipmentId(), ev.shipmentNumber(),
                    ev.orderId(), ev.deliveredAtUtc()));
        }
    }

    @Configuration
    public static class ConfirmShipmentDeliveryEndpoint {

        @Bean
        public RouterFunction<ServerResponse> confirmShipmentDeliveryRoute(
                ConfirmShipmentDeliveryCommandHandler confirmDeliveryHandler,
                IRequestAuthenticator auth) {
            return RouterFunctions.route()
                    .POST("/api/shipments/{id}/deliver", req ->
                            OrbitFunctionalRoutes.guarded(req, auth, "shipments:manage", (r, u) ->
                                    OrbitFunctionalRoutes.noContent(confirmDeliveryHandler.handle(new ConfirmShipmentDeliveryCommand(OrbitFunctionalRoutes.pathUuid(r, "id"))))))
                    .build();
        }
    }
}
