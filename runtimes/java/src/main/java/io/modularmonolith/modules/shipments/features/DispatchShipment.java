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
import io.modularmonolith.modules.shipments.contracts.ShipmentDispatchedIntegrationEvent;
import io.modularmonolith.modules.shipments.database.ShipmentRepository;
import io.modularmonolith.modules.shipments.database.ShipmentsDb;
import io.modularmonolith.modules.shipments.domain.shipments.Shipment;
import io.modularmonolith.modules.shipments.domain.shipments.ShipmentDispatchedDomainEvent;
import io.modularmonolith.modules.shipments.domain.shipments.ShipmentErrors;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

/** The DispatchShipment use case: its request types, handler, endpoint and event handlers. */
public final class DispatchShipment {
    private DispatchShipment() {
    }

    public static record DispatchShipmentCommand(
            UUID shipmentId,
            String carrier,
            String trackingCode) implements ICommand<Void> {
    }

    public static final class DispatchShipmentCommandHandler {
        private final ShipmentRepository shipmentRepo;
        private final IDateTimeProvider clock;
        private final ShipmentsDb uow;

        public DispatchShipmentCommandHandler(
                ShipmentRepository shipmentRepo,
                IDateTimeProvider clock,
                ShipmentsDb uow) {
            this.shipmentRepo = shipmentRepo;
            this.clock = clock;
            this.uow = uow;
        }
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

    public static final class ShipmentDispatchedDomainEventHandler implements IDomainEventHandler<ShipmentDispatchedDomainEvent> {
        private final IEventBus eventBus;

        public ShipmentDispatchedDomainEventHandler(IEventBus eventBus) {
            this.eventBus = eventBus;
        }

        @Override
        public Class<ShipmentDispatchedDomainEvent> eventType() {
            return ShipmentDispatchedDomainEvent.class;
        }

        @Override
        public void handle(ShipmentDispatchedDomainEvent ev) {
            eventBus.publish(new ShipmentDispatchedIntegrationEvent(
                    ev.id(), ev.occurredOnUtc(), ev.shipmentId(), ev.shipmentNumber(),
                    ev.orderId(), ev.carrier(), ev.trackingCode()));
        }
    }

    @Configuration
    public static class DispatchShipmentEndpoint {
        public record DispatchPayload(String carrier, String trackingCode) {
        }

        @Bean
        public RouterFunction<ServerResponse> dispatchShipmentRoute(
                DispatchShipmentCommandHandler dispatchHandler,
                IRequestAuthenticator auth) {
            return RouterFunctions.route()
                    .POST("/api/shipments/{id}/dispatch", req ->
                            AppFunctionalRoutes.guarded(req, auth, "shipments:manage", (r, u) -> {
                                UUID id = AppFunctionalRoutes.pathUuid(r, "id");
                                DispatchPayload body = readRequiredBody(r, DispatchPayload.class);
                                return AppFunctionalRoutes.noContent(dispatchHandler.handle(new DispatchShipmentCommand(id, body.carrier(), body.trackingCode())));
                            }))
                    .build();
        }

        private static <T> T readRequiredBody(ServerRequest req, Class<T> type) {
            try {
                return req.body(type);
            } catch (Exception ex) {
                throw new IllegalArgumentException("Malformed JSON body.", ex);
            }
        }
    }
}
