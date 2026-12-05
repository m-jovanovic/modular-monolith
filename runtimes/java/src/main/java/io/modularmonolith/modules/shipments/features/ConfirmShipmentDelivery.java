package io.modularmonolith.modules.shipments.features;

import io.modularmonolith.common.application.ICommand;
import io.modularmonolith.common.application.IDateTimeProvider;
import io.modularmonolith.common.application.IDomainEventHandler;
import io.modularmonolith.common.application.IEventBus;
import io.modularmonolith.common.application.IRequestAuthenticator;
import io.modularmonolith.common.application.ValidationSupport;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.domain.ValidationDomainError;
import io.modularmonolith.common.presentation.AppFunctionalRoutes;
import io.modularmonolith.modules.shipments.contracts.ShipmentDeliveredIntegrationEvent;
import io.modularmonolith.modules.shipments.database.ShipmentRepository;
import io.modularmonolith.modules.shipments.database.ShipmentsDb;
import io.modularmonolith.modules.shipments.domain.shipments.Shipment;
import io.modularmonolith.modules.shipments.domain.shipments.ShipmentDeliveredDomainEvent;
import io.modularmonolith.modules.shipments.domain.shipments.ShipmentErrors;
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
                            AppFunctionalRoutes.guarded(req, auth, "shipments:manage", (r, u) ->
                                    AppFunctionalRoutes.noContent(confirmDeliveryHandler.handle(new ConfirmShipmentDeliveryCommand(AppFunctionalRoutes.pathUuid(r, "id"))))))
                    .build();
        }
    }
}
