package io.orbit.modules.orders.application;

import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.IDomainEventHandler;
import io.orbit.common.application.IEventBus;
import io.orbit.common.application.PagedList;
import io.orbit.common.domain.Result;
import io.orbit.modules.catalog.publicapi.ICatalogPublicApi;
import io.orbit.modules.orders.application.abstractions.IOrdersReadQueries;
import io.orbit.modules.orders.application.customers.updatecustomerprofile.UpdateCustomerProfileCommand;
import io.orbit.modules.orders.application.customers.updatecustomerprofile.UpdateCustomerProfileCommandHandler;
import io.orbit.modules.orders.application.customers.upsertcustomer.UpsertCustomerCommand;
import io.orbit.modules.orders.application.customers.upsertcustomer.UpsertCustomerCommandHandler;
import io.orbit.modules.orders.application.orders.cancelorder.CancelOrderCommand;
import io.orbit.modules.orders.application.orders.cancelorder.CancelOrderCommandHandler;
import io.orbit.modules.orders.application.orders.cancelorder.OrderCancelledDomainEventHandler;
import io.orbit.modules.orders.application.orders.confirmorderstock.ConfirmOrderStockCommand;
import io.orbit.modules.orders.application.orders.confirmorderstock.ConfirmOrderStockCommandHandler;
import io.orbit.modules.orders.application.orders.getorderbyid.GetOrderByIdQuery;
import io.orbit.modules.orders.application.orders.getorderbyid.GetOrderByIdQueryHandler;
import io.orbit.modules.orders.application.orders.getorderbyid.OrderResponse;
import io.orbit.modules.orders.application.orders.getorders.GetOrdersQuery;
import io.orbit.modules.orders.application.orders.getorders.GetOrdersQueryHandler;
import io.orbit.modules.orders.application.orders.getordersoverview.GetOrdersOverviewQuery;
import io.orbit.modules.orders.application.orders.getordersoverview.GetOrdersOverviewQueryHandler;
import io.orbit.modules.orders.application.orders.getordersoverview.OrdersOverviewResponse;
import io.orbit.modules.orders.application.orders.markorderdelivered.MarkOrderDeliveredCommand;
import io.orbit.modules.orders.application.orders.markorderdelivered.MarkOrderDeliveredCommandHandler;
import io.orbit.modules.orders.application.orders.markordershipped.MarkOrderShippedCommand;
import io.orbit.modules.orders.application.orders.markordershipped.MarkOrderShippedCommandHandler;
import io.orbit.modules.orders.application.orders.placeorder.OrderPlacedDomainEventHandler;
import io.orbit.modules.orders.application.orders.placeorder.PlaceOrderCommand;
import io.orbit.modules.orders.application.orders.placeorder.PlaceOrderCommandHandler;
import io.orbit.modules.orders.application.orders.rejectorderstock.RejectOrderStockCommand;
import io.orbit.modules.orders.application.orders.rejectorderstock.RejectOrderStockCommandHandler;
import io.orbit.modules.orders.domain.abstractions.IOrdersUnitOfWork;
import io.orbit.modules.orders.domain.customers.ICustomerRepository;
import io.orbit.modules.orders.domain.orders.IOrderRepository;
import java.util.List;
import java.util.UUID;

public final class OrdersApplicationFacade {
    private final UpsertCustomerCommandHandler upsertCustomerHandler;
    private final UpdateCustomerProfileCommandHandler updateCustomerProfileHandler;
    private final PlaceOrderCommandHandler placeOrderHandler;
    private final CancelOrderCommandHandler cancelOrderHandler;
    private final ConfirmOrderStockCommandHandler confirmStockHandler;
    private final RejectOrderStockCommandHandler rejectStockHandler;
    private final MarkOrderShippedCommandHandler markShippedHandler;
    private final MarkOrderDeliveredCommandHandler markDeliveredHandler;
    private final GetOrderByIdQueryHandler getOrderByIdHandler;
    private final GetOrdersQueryHandler getOrdersHandler;
    private final GetOrdersOverviewQueryHandler getOverviewHandler;

    public OrdersApplicationFacade(
            ICustomerRepository customerRepo,
            IOrderRepository orderRepo,
            IOrdersReadQueries readQueries,
            ICatalogPublicApi catalogPublicApi,
            IDateTimeProvider clock,
            IOrdersUnitOfWork uow) {
        this.upsertCustomerHandler = new UpsertCustomerCommandHandler(customerRepo, clock, uow);
        this.updateCustomerProfileHandler = new UpdateCustomerProfileCommandHandler(customerRepo, uow);
        this.placeOrderHandler = new PlaceOrderCommandHandler(customerRepo, orderRepo, catalogPublicApi, clock, uow);
        this.cancelOrderHandler = new CancelOrderCommandHandler(orderRepo, clock, uow);
        this.confirmStockHandler = new ConfirmOrderStockCommandHandler(orderRepo, clock, uow);
        this.rejectStockHandler = new RejectOrderStockCommandHandler(orderRepo, clock, uow);
        this.markShippedHandler = new MarkOrderShippedCommandHandler(orderRepo, clock, uow);
        this.markDeliveredHandler = new MarkOrderDeliveredCommandHandler(orderRepo, clock, uow);
        this.getOrderByIdHandler = new GetOrderByIdQueryHandler(readQueries);
        this.getOrdersHandler = new GetOrdersQueryHandler(readQueries);
        this.getOverviewHandler = new GetOrdersOverviewQueryHandler(readQueries);
    }

    public Result<Void> upsertCustomer(UpsertCustomerCommand cmd) {
        return upsertCustomerHandler.handle(cmd);
    }

    public Result<Void> updateCustomerName(UUID customerId, String firstName, String lastName) {
        return updateCustomerProfileHandler.handle(new UpdateCustomerProfileCommand(customerId, firstName, lastName));
    }

    public Result<UUID> placeOrder(PlaceOrderCommand cmd) {
        return placeOrderHandler.handle(cmd);
    }

    public Result<Void> cancelOrder(CancelOrderCommand cmd) {
        return cancelOrderHandler.handle(cmd);
    }

    public Result<Void> confirmStock(UUID orderId) {
        return confirmStockHandler.handle(new ConfirmOrderStockCommand(orderId));
    }

    public Result<Void> rejectStock(UUID orderId, String reason) {
        return rejectStockHandler.handle(new RejectOrderStockCommand(orderId, reason));
    }

    public Result<Void> markShipped(UUID orderId, String carrier, String trackingCode) {
        return markShippedHandler.handle(new MarkOrderShippedCommand(orderId, carrier, trackingCode));
    }

    public Result<Void> markDelivered(UUID orderId) {
        return markDeliveredHandler.handle(new MarkOrderDeliveredCommand(orderId));
    }

    public Result<OrderResponse> getOrderById(UUID orderId) {
        return getOrderById(orderId, null);
    }

    public Result<OrderResponse> getOrderById(UUID orderId, UUID customerId) {
        return getOrderByIdHandler.handle(new GetOrderByIdQuery(orderId, customerId));
    }

    public Result<PagedList<OrderResponse>> getOrders(GetOrdersQuery q) {
        return getOrdersHandler.handle(q);
    }

    public Result<OrdersOverviewResponse> getOverview(UUID customerId) {
        return getOverviewHandler.handle(new GetOrdersOverviewQuery(customerId));
    }

    public static List<IDomainEventHandler<?>> domainEventHandlers(IEventBus eventBus) {
        return List.of(
                new OrderPlacedDomainEventHandler(eventBus),
                new OrderCancelledDomainEventHandler(eventBus));
    }
}
