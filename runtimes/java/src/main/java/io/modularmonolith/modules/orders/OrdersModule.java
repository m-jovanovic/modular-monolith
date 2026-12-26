package io.modularmonolith.modules.orders;

import io.modularmonolith.common.Clock;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.eventbus.IEventBus;
import io.modularmonolith.common.outbox.IDomainEventHandler;
import io.modularmonolith.modules.orders.database.OrdersDb;
import io.modularmonolith.modules.orders.features.ConfirmOrderCancellation.ConfirmOrderCancellationCommand;
import io.modularmonolith.modules.orders.features.ConfirmOrderCancellation.ConfirmOrderCancellationCommandHandler;
import io.modularmonolith.modules.orders.features.CancelOrder.OrderCancelledDomainEventHandler;
import io.modularmonolith.modules.orders.features.ConfirmOrderStock.ConfirmOrderStockCommand;
import io.modularmonolith.modules.orders.features.ConfirmOrderStock.ConfirmOrderStockCommandHandler;
import io.modularmonolith.modules.orders.features.MarkOrderDelivered.MarkOrderDeliveredCommand;
import io.modularmonolith.modules.orders.features.MarkOrderDelivered.MarkOrderDeliveredCommandHandler;
import io.modularmonolith.modules.orders.features.MarkOrderFulfilmentStarted.MarkOrderFulfilmentStartedCommand;
import io.modularmonolith.modules.orders.features.MarkOrderFulfilmentStarted.MarkOrderFulfilmentStartedCommandHandler;
import io.modularmonolith.modules.orders.features.MarkOrderShipped.MarkOrderShippedCommand;
import io.modularmonolith.modules.orders.features.MarkOrderShipped.MarkOrderShippedCommandHandler;
import io.modularmonolith.modules.orders.features.PlaceOrder.OrderPlacedDomainEventHandler;
import io.modularmonolith.modules.orders.features.PlaceOrder.PlaceOrderCommand;
import io.modularmonolith.modules.orders.features.PlaceOrder.PlaceOrderCommandHandler;
import io.modularmonolith.modules.orders.features.RejectOrderStock.RejectOrderStockCommand;
import io.modularmonolith.modules.orders.features.RejectOrderStock.RejectOrderStockCommandHandler;
import io.modularmonolith.modules.orders.features.UpdateCustomerProfile.UpdateCustomerProfileCommand;
import io.modularmonolith.modules.orders.features.UpdateCustomerProfile.UpdateCustomerProfileCommandHandler;
import io.modularmonolith.modules.orders.features.UpsertCustomer.UpsertCustomerCommand;
import io.modularmonolith.modules.orders.features.UpsertCustomer.UpsertCustomerCommandHandler;
import java.util.List;
import java.util.UUID;

public final class OrdersModule {
    private final UpsertCustomerCommandHandler upsertCustomerHandler;
    private final UpdateCustomerProfileCommandHandler updateCustomerProfileHandler;
    private final PlaceOrderCommandHandler placeOrderHandler;
    private final ConfirmOrderStockCommandHandler confirmStockHandler;
    private final RejectOrderStockCommandHandler rejectStockHandler;
    private final MarkOrderShippedCommandHandler markShippedHandler;
    private final MarkOrderDeliveredCommandHandler markDeliveredHandler;
    private final MarkOrderFulfilmentStartedCommandHandler markFulfilmentStartedHandler;
    private final ConfirmOrderCancellationCommandHandler confirmCancellationHandler;

    public OrdersModule(
            PlaceOrderCommandHandler placeOrderHandler,
            Clock clock,
            OrdersDb uow) {
        this.upsertCustomerHandler = new UpsertCustomerCommandHandler(clock, uow);
        this.updateCustomerProfileHandler = new UpdateCustomerProfileCommandHandler(clock, uow);
        this.placeOrderHandler = placeOrderHandler;
        this.confirmStockHandler = new ConfirmOrderStockCommandHandler(clock, uow);
        this.rejectStockHandler = new RejectOrderStockCommandHandler(clock, uow);
        this.markShippedHandler = new MarkOrderShippedCommandHandler(clock, uow);
        this.markDeliveredHandler = new MarkOrderDeliveredCommandHandler(clock, uow);
        this.markFulfilmentStartedHandler = new MarkOrderFulfilmentStartedCommandHandler(clock, uow);
        this.confirmCancellationHandler = new ConfirmOrderCancellationCommandHandler(clock, uow);
    }

    public Result<Void> upsertCustomer(UpsertCustomerCommand cmd) {
        return upsertCustomerHandler.handle(cmd);
    }

    public Result<Void> updateCustomerProfile(UpdateCustomerProfileCommand cmd) {
        return updateCustomerProfileHandler.handle(cmd);
    }

    public Result<UUID> placeOrder(PlaceOrderCommand cmd) {
        return placeOrderHandler.handle(cmd);
    }

    public Result<Void> confirmStock(ConfirmOrderStockCommand cmd) {
        return confirmStockHandler.handle(cmd);
    }

    public Result<Void> rejectStock(RejectOrderStockCommand cmd) {
        return rejectStockHandler.handle(cmd);
    }

    public Result<Void> markShipped(MarkOrderShippedCommand cmd) {
        return markShippedHandler.handle(cmd);
    }

    public Result<Void> markFulfilmentStarted(MarkOrderFulfilmentStartedCommand cmd) {
        return markFulfilmentStartedHandler.handle(cmd);
    }

    public Result<Void> confirmCancellation(ConfirmOrderCancellationCommand cmd) {
        return confirmCancellationHandler.handle(cmd);
    }

    public Result<Void> markDelivered(MarkOrderDeliveredCommand cmd) {
        return markDeliveredHandler.handle(cmd);
    }

    public static List<IDomainEventHandler<?>> domainEventHandlers(IEventBus eventBus) {
        return List.of(
                new OrderPlacedDomainEventHandler(eventBus),
                new OrderCancelledDomainEventHandler(eventBus));
    }
}
