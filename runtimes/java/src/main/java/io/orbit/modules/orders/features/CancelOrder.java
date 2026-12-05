package io.orbit.modules.orders.features;

import io.orbit.common.application.ICommand;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.IDomainEventHandler;
import io.orbit.common.application.IEventBus;
import io.orbit.common.application.IRequestAuthenticator;
import io.orbit.common.application.ValidationSupport;
import io.orbit.common.domain.Result;
import io.orbit.common.domain.ValidationDomainError;
import io.orbit.common.presentation.OrbitFunctionalRoutes;
import io.orbit.modules.orders.contracts.OrderCancelledIntegrationEvent;
import io.orbit.modules.orders.database.OrderRepository;
import io.orbit.modules.orders.database.OrdersDb;
import io.orbit.modules.orders.domain.orders.Order;
import io.orbit.modules.orders.domain.orders.OrderCancelledDomainEvent;
import io.orbit.modules.orders.domain.orders.OrderErrors;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

/** The CancelOrder use case: its request types, handler, endpoint and event handlers. */
public final class CancelOrder {
    private CancelOrder() {
    }

    public static record CancelOrderCommand(UUID orderId, String reason, UUID customerId) implements ICommand<Void> {
        public CancelOrderCommand(UUID orderId, String reason) {
            this(orderId, reason, null);
        }
    }

    public static final class CancelOrderCommandHandler {
        private final OrderRepository orderRepo;
        private final IDateTimeProvider clock;
        private final OrdersDb uow;

        public CancelOrderCommandHandler(
                OrderRepository orderRepo,
                IDateTimeProvider clock,
                OrdersDb uow) {
            this.orderRepo = orderRepo;
            this.clock = clock;
            this.uow = uow;
        }
        public Result<Void> handle(CancelOrderCommand cmd) {
            String reason = cmd.reason() != null ? cmd.reason() : "Cancelled via API";
            Optional<ValidationDomainError> err = ValidationSupport.create()
                    .notEmptyUuid("OrderId", cmd.orderId())
                    .maxLength("Reason", reason, 500)
                    .build();
            if (err.isPresent()) {
                return Result.failure(err.get());
            }
            return uow.inTransaction(() -> {
                Optional<Order> opt = orderRepo.getOrderById(cmd.orderId());
                if (opt.isEmpty() || (cmd.customerId() != null && !cmd.customerId().equals(opt.get().customerId()))) {
                    return Result.failure(OrderErrors.notFound(cmd.orderId()));
                }
                Order order = opt.get();
                Result<Void> res = order.cancel(reason, clock.utcNow());
                if (res.isFailure()) {
                    return res;
                }
                orderRepo.update(order);
                return Result.success();
            });
        }
    }

    public static final class OrderCancelledDomainEventHandler implements IDomainEventHandler<OrderCancelledDomainEvent> {
        private final IEventBus eventBus;

        public OrderCancelledDomainEventHandler(IEventBus eventBus) {
            this.eventBus = eventBus;
        }

        @Override
        public Class<OrderCancelledDomainEvent> eventType() {
            return OrderCancelledDomainEvent.class;
        }

        @Override
        public void handle(OrderCancelledDomainEvent ev) {
            eventBus.publish(new OrderCancelledIntegrationEvent(
                    ev.id(), ev.occurredOnUtc(), ev.orderId(), ev.orderNumber(), ev.reason()));
        }
    }

    @Configuration
    public static class CancelOrderEndpoint {
        public record CancelPayload(String reason) {
        }

        @Bean
        public RouterFunction<ServerResponse> cancelOrderRoute(
                CancelOrderCommandHandler cancelOrderHandler,
                IRequestAuthenticator auth) {
            return RouterFunctions.route()
                    .POST("/api/orders/{id}/cancel", req ->
                            OrbitFunctionalRoutes.guarded(req, auth, "orders:create", (r, u) -> {
                                UUID id = OrbitFunctionalRoutes.pathUuid(r, "id");
                                CancelPayload payload = readOptionalBody(r, CancelPayload.class);
                                String reason = (payload != null && payload.reason() != null)
                                        ? payload.reason()
                                        : "Cancelled via API";
                                return OrbitFunctionalRoutes.noContent(cancelOrderHandler.handle(new CancelOrderCommand(id, reason,
                                        u.permissions().contains("orders:manage") ? null : u.userId())));
                            }))
                    .build();
        }

        private static <T> T readOptionalBody(ServerRequest req, Class<T> type) {
            try {
                long len = req.headers().contentLength().orElse(-1L);
                if (len == 0L) {
                    return null;
                }
                return req.body(type);
            } catch (Exception ex) {
                return null;
            }
        }
    }
}
