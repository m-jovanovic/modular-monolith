package io.orbit.modules.orders.application.orders.placeorder;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.ValidationSupport;
import io.orbit.common.domain.Result;
import io.orbit.common.domain.ValidationDomainError;
import io.orbit.modules.catalog.publicapi.ICatalogPublicApi;
import io.orbit.modules.catalog.publicapi.ProductSnapshot;
import io.orbit.modules.orders.domain.abstractions.IOrdersUnitOfWork;
import io.orbit.modules.orders.domain.customers.Customer;
import io.orbit.modules.orders.domain.customers.ICustomerRepository;
import io.orbit.modules.orders.domain.orders.IOrderRepository;
import io.orbit.modules.orders.domain.orders.Order;
import io.orbit.modules.orders.domain.orders.OrderErrors;
import io.orbit.modules.orders.domain.orders.OrderLineSnapshot;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public final class PlaceOrderCommandHandler implements ICommandHandler<PlaceOrderCommand, UUID> {
    private final ICustomerRepository customerRepo;
    private final IOrderRepository orderRepo;
    private final ICatalogPublicApi catalogPublicApi;
    private final IDateTimeProvider clock;
    private final IOrdersUnitOfWork uow;

    public PlaceOrderCommandHandler(
            ICustomerRepository customerRepo,
            IOrderRepository orderRepo,
            ICatalogPublicApi catalogPublicApi,
            IDateTimeProvider clock,
            IOrdersUnitOfWork uow) {
        this.customerRepo = customerRepo;
        this.orderRepo = orderRepo;
        this.catalogPublicApi = catalogPublicApi;
        this.clock = clock;
        this.uow = uow;
    }

    @Override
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
