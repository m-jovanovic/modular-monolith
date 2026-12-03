package io.orbit.modules.orders.application;

import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.PagedList;
import io.orbit.common.application.ValidationSupport;
import io.orbit.common.domain.Result;
import io.orbit.common.domain.ValidationDomainError;
import io.orbit.modules.catalog.publicapi.ICatalogPublicApi;
import io.orbit.modules.catalog.publicapi.ICatalogPublicApi.ProductSnapshot;
import io.orbit.modules.orders.application.OrdersContracts.CancelOrderCommand;
import io.orbit.modules.orders.application.OrdersContracts.GetOrdersQuery;
import io.orbit.modules.orders.application.OrdersContracts.IOrdersReadQueries;
import io.orbit.modules.orders.application.OrdersContracts.OrderResponse;
import io.orbit.modules.orders.application.OrdersContracts.OrdersOverviewResponse;
import io.orbit.modules.orders.application.OrdersContracts.PlaceOrderCommand;
import io.orbit.modules.orders.application.OrdersContracts.PlaceOrderLineRequest;
import io.orbit.modules.orders.application.OrdersContracts.UpsertCustomerCommand;
import io.orbit.modules.orders.domain.Customer;
import io.orbit.modules.orders.domain.Order;
import io.orbit.modules.orders.domain.OrdersDomainTypes.ICustomerRepository;
import io.orbit.modules.orders.domain.OrdersDomainTypes.IOrderRepository;
import io.orbit.modules.orders.domain.OrdersDomainTypes.IOrdersUnitOfWork;
import io.orbit.modules.orders.domain.OrdersDomainTypes.OrderErrors;
import io.orbit.modules.orders.domain.OrdersDomainTypes.OrderLineSnapshot;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public final class OrdersApplicationFacade {
    private final ICustomerRepository customerRepo;
    private final IOrderRepository orderRepo;
    private final IOrdersReadQueries readQueries;
    private final ICatalogPublicApi catalogPublicApi;
    private final IDateTimeProvider clock;
    private final IOrdersUnitOfWork uow;

    public OrdersApplicationFacade(
            ICustomerRepository customerRepo,
            IOrderRepository orderRepo,
            IOrdersReadQueries readQueries,
            ICatalogPublicApi catalogPublicApi,
            IDateTimeProvider clock,
            IOrdersUnitOfWork uow) {
        this.customerRepo = customerRepo;
        this.orderRepo = orderRepo;
        this.readQueries = readQueries;
        this.catalogPublicApi = catalogPublicApi;
        this.clock = clock;
        this.uow = uow;
    }

    public Result<Void> upsertCustomer(UpsertCustomerCommand cmd) {
        return uow.inTransaction(() -> {
            Optional<Customer> opt = customerRepo.getCustomerById(cmd.customerId());
            if (opt.isEmpty()) {
                Customer created = Customer.create(
                        cmd.customerId(), cmd.email(), cmd.firstName(), cmd.lastName(), clock.utcNow());
                customerRepo.insert(created);
            } else {
                Customer existing = opt.get();
                existing.updateName(cmd.firstName(), cmd.lastName());
                customerRepo.update(existing);
            }
            return Result.success();
        });
    }

    public Result<Void> updateCustomerName(UUID customerId, String firstName, String lastName) {
        return uow.inTransaction(() -> {
            customerRepo.getCustomerById(customerId).ifPresent(c -> {
                c.updateName(firstName, lastName);
                customerRepo.update(c);
            });
            return Result.success();
        });
    }

    public Result<UUID> placeOrder(PlaceOrderCommand cmd) {
        ValidationSupport v = ValidationSupport.create()
                .notEmptyUuid("CustomerId", cmd.customerId())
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

    public Result<Void> cancelOrder(CancelOrderCommand cmd) {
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
            if (opt.isEmpty()) {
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

    public Result<Void> confirmStock(UUID orderId) {
        return uow.inTransaction(() -> {
            orderRepo.getOrderById(orderId).ifPresent(o -> {
                o.confirmStock(clock.utcNow());
                orderRepo.update(o);
            });
            return Result.success();
        });
    }

    public Result<Void> rejectStock(UUID orderId, String reason) {
        return uow.inTransaction(() -> {
            orderRepo.getOrderById(orderId).ifPresent(o -> {
                o.rejectNoStock(reason, clock.utcNow());
                orderRepo.update(o);
            });
            return Result.success();
        });
    }

    public Result<Void> markShipped(UUID orderId, String carrier, String trackingCode) {
        return uow.inTransaction(() -> {
            orderRepo.getOrderById(orderId).ifPresent(o -> {
                o.markShipped(carrier, trackingCode, clock.utcNow());
                orderRepo.update(o);
            });
            return Result.success();
        });
    }

    public Result<Void> markDelivered(UUID orderId) {
        return uow.inTransaction(() -> {
            orderRepo.getOrderById(orderId).ifPresent(o -> {
                o.markDelivered(clock.utcNow());
                orderRepo.update(o);
            });
            return Result.success();
        });
    }

    public Result<OrderResponse> getOrderById(UUID orderId) {
        return readQueries.findOrderById(orderId)
                .map(Result::success)
                .orElseGet(() -> Result.failure(OrderErrors.notFound(orderId)));
    }

    public Result<PagedList<OrderResponse>> getOrders(GetOrdersQuery q) {
        int page = Math.max(1, q.page());
        int pageSize = Math.clamp(q.pageSize(), 1, 100);
        String status = (q.status() == null || q.status().isBlank()) ? null : q.status().trim();
        return Result.success(readQueries.findOrders(q.customerId(), status, page, pageSize));
    }

    public Result<OrdersOverviewResponse> getOverview() {
        return Result.success(readQueries.computeOverview());
    }
}
