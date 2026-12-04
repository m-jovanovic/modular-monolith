package io.orbit.modules.inventory.application;

import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.IDomainEventHandler;
import io.orbit.common.application.IEventBus;
import io.orbit.common.domain.Result;
import io.orbit.modules.inventory.application.abstractions.IInventoryReadQueries;
import io.orbit.modules.inventory.application.purchaseorders.create.CreatePurchaseOrder;
import io.orbit.modules.inventory.application.purchaseorders.create.CreatePurchaseOrderHandler;
import io.orbit.modules.inventory.application.purchaseorders.receive.ReceivePurchaseOrder;
import io.orbit.modules.inventory.application.purchaseorders.receive.ReceivePurchaseOrderHandler;
import io.orbit.modules.inventory.application.purchaseorders.cancel.CancelPurchaseOrderHandler;
import io.orbit.modules.inventory.application.purchaseorders.listorders.ListPurchaseOrdersHandler;
import io.orbit.modules.inventory.application.purchaseorders.listorders.PurchaseOrderResponse;
import io.orbit.modules.inventory.domain.purchaseorders.IPurchaseOrderRepository;
import io.orbit.modules.inventory.application.movements.getstockmovements.GetStockMovementsQuery;
import io.orbit.modules.inventory.application.movements.getstockmovements.GetStockMovementsQueryHandler;
import io.orbit.modules.inventory.application.movements.getstockmovements.StockMovementResponse;
import io.orbit.modules.inventory.application.reservations.commitdispatchedstock.CommitDispatchedStockCommand;
import io.orbit.modules.inventory.application.reservations.commitdispatchedstock.CommitDispatchedStockCommandHandler;
import io.orbit.modules.inventory.application.reservations.releaseorderstock.ReleaseOrderStockCommand;
import io.orbit.modules.inventory.application.reservations.releaseorderstock.ReleaseOrderStockCommandHandler;
import io.orbit.modules.inventory.application.reservations.reserveorderstock.OrderStockRejectedDomainEventHandler;
import io.orbit.modules.inventory.application.reservations.reserveorderstock.OrderStockReservedDomainEventHandler;
import io.orbit.modules.inventory.application.reservations.reserveorderstock.ReserveOrderStockCommand;
import io.orbit.modules.inventory.application.reservations.reserveorderstock.ReserveOrderStockCommandHandler;
import io.orbit.modules.inventory.application.stock.adjuststock.AdjustStockCommand;
import io.orbit.modules.inventory.application.stock.adjuststock.AdjustStockCommandHandler;
import io.orbit.modules.inventory.application.stock.adjuststock.LowStockDetectedDomainEventHandler;
import io.orbit.modules.inventory.application.stock.getstockbyproduct.GetStockByProductQuery;
import io.orbit.modules.inventory.application.stock.getstockbyproduct.GetStockByProductQueryHandler;
import io.orbit.modules.inventory.application.stock.getstockitems.GetStockItemsQuery;
import io.orbit.modules.inventory.application.stock.getstockitems.GetStockItemsQueryHandler;
import io.orbit.modules.inventory.application.stock.getstockitems.StockItemResponse;
import io.orbit.modules.inventory.application.stock.markstockdiscontinued.MarkStockDiscontinuedCommand;
import io.orbit.modules.inventory.application.stock.markstockdiscontinued.MarkStockDiscontinuedCommandHandler;
import io.orbit.modules.inventory.application.stock.provisionstockitem.ProvisionStockItemCommand;
import io.orbit.modules.inventory.application.stock.provisionstockitem.ProvisionStockItemCommandHandler;
import io.orbit.modules.inventory.application.stock.restockitem.RestockItemCommand;
import io.orbit.modules.inventory.application.stock.restockitem.RestockItemCommandHandler;
import io.orbit.modules.inventory.domain.abstractions.IInventoryUnitOfWork;
import io.orbit.modules.inventory.domain.reservations.IStockReservationRepository;
import io.orbit.modules.inventory.domain.stock.IStockRepository;
import java.util.List;
import java.util.UUID;

public final class InventoryApplicationFacade {
    private final ProvisionStockItemCommandHandler provisionHandler;
    private final RestockItemCommandHandler restockHandler;
    private final AdjustStockCommandHandler adjustHandler;
    private final ReserveOrderStockCommandHandler reserveHandler;
    private final ReleaseOrderStockCommandHandler releaseHandler;
    private final CommitDispatchedStockCommandHandler commitHandler;
    private final MarkStockDiscontinuedCommandHandler markDiscontinuedHandler;
    private final CreatePurchaseOrderHandler createPurchaseOrder;
    private final ReceivePurchaseOrderHandler receivePurchaseOrder;
    private final CancelPurchaseOrderHandler cancelPurchaseOrder;
    private final ListPurchaseOrdersHandler listPurchaseOrders;
    private final GetStockItemsQueryHandler getStockItemsHandler;
    private final GetStockByProductQueryHandler getStockByProductHandler;
    private final GetStockMovementsQueryHandler getMovementsHandler;

    public InventoryApplicationFacade(
            IStockRepository stockRepo,
            IStockReservationRepository reservationRepo,
            IPurchaseOrderRepository purchases,
            IInventoryReadQueries readQueries,
            IDateTimeProvider clock,
            IInventoryUnitOfWork uow) {
        this.createPurchaseOrder = new CreatePurchaseOrderHandler(purchases, stockRepo, clock, uow);
        this.receivePurchaseOrder = new ReceivePurchaseOrderHandler(purchases, stockRepo, clock, uow);
        this.cancelPurchaseOrder = new CancelPurchaseOrderHandler(purchases, clock, uow);
        this.listPurchaseOrders = new ListPurchaseOrdersHandler(readQueries);
        this.provisionHandler = new ProvisionStockItemCommandHandler(stockRepo, clock, uow);
        this.restockHandler = new RestockItemCommandHandler(stockRepo, clock, uow);
        this.adjustHandler = new AdjustStockCommandHandler(stockRepo, clock, uow);
        this.reserveHandler = new ReserveOrderStockCommandHandler(stockRepo, reservationRepo, clock, uow);
        this.releaseHandler = new ReleaseOrderStockCommandHandler(stockRepo, reservationRepo, clock, uow);
        this.commitHandler = new CommitDispatchedStockCommandHandler(stockRepo, reservationRepo, clock, uow);
        this.markDiscontinuedHandler = new MarkStockDiscontinuedCommandHandler(stockRepo, clock, uow);
        this.getStockItemsHandler = new GetStockItemsQueryHandler(readQueries);
        this.getStockByProductHandler = new GetStockByProductQueryHandler(readQueries);
        this.getMovementsHandler = new GetStockMovementsQueryHandler(readQueries);
    }

    public Result<UUID> createPurchaseOrder(CreatePurchaseOrder cmd) {
        return createPurchaseOrder.handle(cmd);
    }

    public Result<Void> receivePurchaseOrder(ReceivePurchaseOrder cmd) {
        return receivePurchaseOrder.handle(cmd);
    }

    public Result<Void> cancelPurchaseOrder(UUID id) {
        return cancelPurchaseOrder.handle(id);
    }

    public List<PurchaseOrderResponse> listPurchaseOrders() {
        return listPurchaseOrders.handle();
    }

    public Result<Void> provisionStockItem(ProvisionStockItemCommand cmd) {
        return provisionHandler.handle(cmd);
    }

    public Result<Void> restock(RestockItemCommand cmd) {
        return restockHandler.handle(cmd);
    }

    public Result<Void> adjust(AdjustStockCommand cmd) {
        return adjustHandler.handle(cmd);
    }

    public Result<Void> reserveOrderStock(ReserveOrderStockCommand cmd) {
        return reserveHandler.handle(cmd);
    }

    public Result<Void> releaseOrderStock(ReleaseOrderStockCommand cmd) {
        return releaseHandler.handle(cmd);
    }

    public Result<Void> commitDispatchedStock(CommitDispatchedStockCommand cmd) {
        return commitHandler.handle(cmd);
    }

    public Result<Void> markDiscontinued(MarkStockDiscontinuedCommand cmd) {
        return markDiscontinuedHandler.handle(cmd);
    }

    public Result<List<StockItemResponse>> getStockItems(boolean lowStockOnly) {
        return getStockItemsHandler.handle(new GetStockItemsQuery(lowStockOnly));
    }

    public Result<StockItemResponse> getStockByProduct(UUID productId) {
        return getStockByProductHandler.handle(new GetStockByProductQuery(productId));
    }

    public Result<List<StockMovementResponse>> getMovements(UUID productId, int limit) {
        return getMovementsHandler.handle(new GetStockMovementsQuery(productId, limit));
    }

    public static List<IDomainEventHandler<?>> domainEventHandlers(IEventBus eventBus) {
        return List.of(
                new OrderStockReservedDomainEventHandler(eventBus),
                new OrderStockRejectedDomainEventHandler(eventBus),
                new LowStockDetectedDomainEventHandler(eventBus));
    }
}
