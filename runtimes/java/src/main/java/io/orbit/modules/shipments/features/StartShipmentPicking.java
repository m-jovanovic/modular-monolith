package io.orbit.modules.shipments.features;

import io.orbit.common.application.ICommand;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.IRequestAuthenticator;
import io.orbit.common.application.ValidationSupport;
import io.orbit.common.domain.Result;
import io.orbit.common.domain.ValidationDomainError;
import io.orbit.common.presentation.OrbitFunctionalRoutes;
import io.orbit.modules.shipments.database.ShipmentRepository;
import io.orbit.modules.shipments.database.ShipmentsDb;
import io.orbit.modules.shipments.domain.shipments.Shipment;
import io.orbit.modules.shipments.domain.shipments.ShipmentErrors;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerResponse;

/** The StartShipmentPicking use case: its request types, handler, endpoint and event handlers. */
public final class StartShipmentPicking {
    private StartShipmentPicking() {
    }

    public static record StartShipmentPickingCommand(UUID shipmentId) implements ICommand<Void> {
    }

    public static final class StartShipmentPickingCommandHandler {
        private final ShipmentRepository shipmentRepo;
        private final IDateTimeProvider clock;
        private final ShipmentsDb uow;

        public StartShipmentPickingCommandHandler(
                ShipmentRepository shipmentRepo,
                IDateTimeProvider clock,
                ShipmentsDb uow) {
            this.shipmentRepo = shipmentRepo;
            this.clock = clock;
            this.uow = uow;
        }
        public Result<Void> handle(StartShipmentPickingCommand cmd) {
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
                Result<Void> r = s.startPicking(clock.utcNow());
                if (r.isFailure()) {
                    return r;
                }
                shipmentRepo.update(s);
                return Result.success();
            });
        }
    }

    @Configuration
    public static class StartShipmentPickingEndpoint {

        @Bean
        public RouterFunction<ServerResponse> startShipmentPickingRoute(
                StartShipmentPickingCommandHandler startPickingHandler,
                IRequestAuthenticator auth) {
            return RouterFunctions.route()
                    .POST("/api/shipments/{id}/start-picking", req ->
                            OrbitFunctionalRoutes.guarded(req, auth, "shipments:manage", (r, u) ->
                                    OrbitFunctionalRoutes.noContent(startPickingHandler.handle(new StartShipmentPickingCommand(OrbitFunctionalRoutes.pathUuid(r, "id"))))))
                    .build();
        }
    }
}
