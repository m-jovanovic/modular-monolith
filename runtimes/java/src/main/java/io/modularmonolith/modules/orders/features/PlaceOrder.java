package io.modularmonolith.modules.orders.features;

import io.modularmonolith.common.application.ICommand;
import io.modularmonolith.common.application.IDateTimeProvider;
import io.modularmonolith.common.application.IDomainEventHandler;
import io.modularmonolith.common.application.IEventBus;
import io.modularmonolith.common.application.IRequestAuthenticator;
import io.modularmonolith.common.application.ValidationSupport;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.domain.ValidationDomainError;
import io.modularmonolith.common.presentation.ApiResults;
import io.modularmonolith.common.presentation.AppFunctionalRoutes;
import io.modularmonolith.modules.catalog.contracts.ICatalogPublicApi;
import io.modularmonolith.modules.catalog.contracts.ProductSnapshot;
import io.modularmonolith.modules.orders.contracts.OrderLineItemContract;
import io.modularmonolith.modules.orders.contracts.OrderPlacedIntegrationEvent;
import io.modularmonolith.modules.orders.database.CustomerRepository;
import io.modularmonolith.modules.orders.database.OrderRepository;
import io.modularmonolith.modules.orders.database.OrdersDb;
import io.modularmonolith.modules.orders.domain.customers.Customer;
import io.modularmonolith.modules.orders.domain.orders.Order;
import io.modularmonolith.modules.orders.domain.orders.OrderErrors;
import io.modularmonolith.modules.orders.domain.orders.OrderLineSnapshot;
import io.modularmonolith.modules.orders.domain.orders.OrderPlacedDomainEvent;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

/** The PlaceOrder use case: its request types, handler, endpoint and event handlers. */
public final class PlaceOrder {
    private PlaceOrder() {
    }

    public static final class OrderPlacedDomainEventHandler implements IDomainEventHandler<OrderPlacedDomainEvent> {
        private final IEventBus eventBus;

        public OrderPlacedDomainEventHandler(IEventBus eventBus) {
            this.eventBus = eventBus;
        }

        @Override
        public Class<OrderPlacedDomainEvent> eventType() {
            return OrderPlacedDomainEvent.class;
        }

        @Override
        public void handle(OrderPlacedDomainEvent ev) {
            List<OrderLineItemContract> items = ev.items().stream()
                    .map(i -> new OrderLineItemContract(
                            i.productId(), i.sku(), i.productName(), i.quantity(), i.unitPrice()))
                    .toList();
            eventBus.publish(new OrderPlacedIntegrationEvent(
                    ev.id(), ev.occurredOnUtc(), ev.orderId(), ev.orderNumber(),
                    ev.customerId(), ev.customerName(), ev.recipientName(), ev.customerEmail(),
                    ev.shippingStreet(), ev.shippingCity(), ev.shippingCountry(), ev.shippingPostalCode(),
                    items));
        }
    }

    public static record PlaceOrderCommand(
            UUID customerId,
            String fallbackEmail,
            String recipientName,
            String shippingStreet,
            String shippingCity,
            String shippingCountry,
            String shippingPostalCode,
            List<PlaceOrderLineRequest> items) implements ICommand<UUID> {
    }

    public static final class PlaceOrderCommandHandler {
        private final CustomerRepository customerRepo;
        private final OrderRepository orderRepo;
        private final ICatalogPublicApi catalogPublicApi;
        private final IDateTimeProvider clock;
        private final OrdersDb uow;

        public PlaceOrderCommandHandler(
                CustomerRepository customerRepo,
                OrderRepository orderRepo,
                ICatalogPublicApi catalogPublicApi,
                IDateTimeProvider clock,
                OrdersDb uow) {
            this.customerRepo = customerRepo;
            this.orderRepo = orderRepo;
            this.catalogPublicApi = catalogPublicApi;
            this.clock = clock;
            this.uow = uow;
        }
        public Result<UUID> handle(PlaceOrderCommand cmd) {
            ValidationSupport v = ValidationSupport.create()
                    .notEmptyUuid("CustomerId", cmd.customerId())
                    .maxCodePoints("RecipientName", cmd.recipientName() == null ? null : cmd.recipientName().strip(), 200)
                    .notBlank("ShippingStreet", cmd.shippingStreet()).maxLength("ShippingStreet", cmd.shippingStreet(), 250)
                    .notBlank("ShippingCity", cmd.shippingCity()).maxLength("ShippingCity", cmd.shippingCity(), 100)
                    .notBlank("ShippingCountry", cmd.shippingCountry()).maxLength("ShippingCountry", cmd.shippingCountry(), 100)
                    .notBlank("ShippingPostalCode", cmd.shippingPostalCode()).maxLength("ShippingPostalCode", cmd.shippingPostalCode(), 30)
                    .notEmptyCollection("Items", cmd.items());
            if (cmd.items() != null) {
                for (PlaceOrderLineRequest line : cmd.items()) {
                    if (line == null) {
                        v.addError("Items.Null", "Order item must not be null.");
                    } else {
                        v.notEmptyUuid("ProductId", line.productId())
                                .greaterThanZero("Quantity", line.quantity())
                                .maxValue("Quantity", line.quantity(), 10_000);
                    }
                }
            }
            Optional<ValidationDomainError> err = v.build();
            if (err.isPresent()) {
                return Result.failure(err.get());
            }

            Map<UUID, Integer> consolidated = new LinkedHashMap<>();
            for (PlaceOrderLineRequest req : cmd.items()) {
                consolidated.merge(req.productId(), req.quantity(), Integer::sum);
            }

            Map<UUID, ProductSnapshot> activeProducts =
                    catalogPublicApi.getActiveProductsByIds(consolidated.keySet());

            List<OrderLineSnapshot> snapshots = new ArrayList<>(consolidated.size());
            String currency = null;
            for (Map.Entry<UUID, Integer> entry : consolidated.entrySet()) {
                ProductSnapshot snap = activeProducts.get(entry.getKey());
                if (snap == null) {
                    return Result.failure(OrderErrors.productUnavailable(entry.getKey()));
                }
                if (currency == null) {
                    currency = snap.currency();
                } else if (!currency.equalsIgnoreCase(snap.currency())) {
                    return Result.failure(OrderErrors.MIXED_CURRENCIES);
                }
                snapshots.add(new OrderLineSnapshot(
                        snap.productId(), snap.sku(), snap.name(), entry.getValue(), snap.unitPrice()));
            }

            final String resolvedCurrency = currency != null ? currency : "USD";
            return uow.inTransaction(() -> {
                Instant now = clock.utcNow();
                Customer customer = customerRepo.getCustomerById(cmd.customerId()).orElse(null);
                if (customer == null) {
                    if (cmd.fallbackEmail() == null || cmd.fallbackEmail().isBlank()) {
                        return Result.failure(OrderErrors.customerNotFound(cmd.customerId()));
                    }
                    String fallbackName = (cmd.recipientName() != null && !cmd.recipientName().isBlank())
                            ? cmd.recipientName()
                            : cmd.fallbackEmail().split("@")[0];
                    customer = Customer.create(cmd.customerId(), cmd.fallbackEmail(), fallbackName, "", now);
                    customerRepo.insert(customer);
                }

                Result<Order> created = Order.create(
                        customer.id(),
                        customer.fullName(),
                        cmd.recipientName(),
                        customer.email(),
                        cmd.shippingStreet(),
                        cmd.shippingCity(),
                        cmd.shippingCountry(),
                        cmd.shippingPostalCode(),
                        resolvedCurrency,
                        snapshots,
                        now);
                if (created.isFailure()) {
                    return Result.failure(created.error());
                }
                orderRepo.insert(created.value());
                return Result.success(created.value().id());
            });
        }
    }

    public static record PlaceOrderLineRequest(UUID productId, int quantity) {
    }

    @Configuration
    public static class PlaceOrderEndpoint {
        public record OrderLinePayload(UUID productId, int quantity) {
        }

        public record PlaceOrderPayload(
                String recipientName,
                String shippingStreet,
                String shippingCity,
                String shippingCountry,
                String shippingPostalCode,
                List<OrderLinePayload> items) {
        }

        @Bean
        public RouterFunction<ServerResponse> placeOrderRoute(
                PlaceOrderCommandHandler placeOrderHandler,
                IRequestAuthenticator auth) {
            return RouterFunctions.route()
                    .POST("/api/orders", req ->
                            AppFunctionalRoutes.guarded(req, auth, "orders:create", (r, u) -> {
                                PlaceOrderPayload p = readRequiredBody(r, PlaceOrderPayload.class);
                                List<PlaceOrderLineRequest> lines = p.items() == null
                                        ? List.of()
                                        : p.items().stream()
                                                .map(i -> new PlaceOrderLineRequest(i.productId(), i.quantity()))
                                                .toList();
                                return placeOrderHandler.handle(new PlaceOrderCommand(
                                                u.userId(),
                                                u.email(),
                                                p.recipientName(),
                                                p.shippingStreet(),
                                                p.shippingCity(),
                                                p.shippingCountry(),
                                                p.shippingPostalCode(),
                                                lines))
                                        .match(
                                                id -> AppFunctionalRoutes.created("/api/orders/" + id, Map.of("orderId", id)),
                                                fail -> AppFunctionalRoutes.fromEntity(ApiResults.problem(fail)));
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
