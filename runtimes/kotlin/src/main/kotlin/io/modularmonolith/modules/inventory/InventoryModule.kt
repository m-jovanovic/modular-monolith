package io.modularmonolith.modules.inventory

import io.modularmonolith.common.modules.AppModule
import io.modularmonolith.common.modules.ModuleServices
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.modules.inventory.database.InventoryDb
import io.modularmonolith.modules.inventory.database.InventoryQueries
import io.modularmonolith.modules.inventory.features.AdjustStock
import io.modularmonolith.modules.inventory.features.CancelPurchaseOrder
import io.modularmonolith.modules.inventory.features.CommitDispatchedStock
import io.modularmonolith.modules.inventory.features.CreatePurchaseOrder
import io.modularmonolith.modules.inventory.features.DemoOpeningStock
import io.modularmonolith.modules.inventory.features.LowStockDetectedHandler
import io.modularmonolith.modules.inventory.features.MarkStockDiscontinued
import io.modularmonolith.modules.inventory.features.OrderCancellationAcceptedHandler
import io.modularmonolith.modules.inventory.features.OrderPlacedHandler
import io.modularmonolith.modules.inventory.features.OrderStockRejectedHandler
import io.modularmonolith.modules.inventory.features.OrderStockReservedHandler
import io.modularmonolith.modules.inventory.features.ProductDiscontinuedHandler
import io.modularmonolith.modules.inventory.features.ProductPublishedHandler
import io.modularmonolith.modules.inventory.features.ProvisionStockItem
import io.modularmonolith.modules.inventory.features.ReceivePurchaseOrder
import io.modularmonolith.modules.inventory.features.ReleaseOrderStock
import io.modularmonolith.modules.inventory.features.ReserveOrderStock
import io.modularmonolith.modules.inventory.features.RestockItem
import io.modularmonolith.modules.inventory.features.ShipmentDispatchedHandler
import io.modularmonolith.modules.inventory.features.adjustStock
import io.modularmonolith.modules.inventory.features.cancelPurchaseOrder
import io.modularmonolith.modules.inventory.features.createPurchaseOrder
import io.modularmonolith.modules.inventory.features.getInventoryOverview
import io.modularmonolith.modules.inventory.features.getPurchaseOrders
import io.modularmonolith.modules.inventory.features.getStockByProduct
import io.modularmonolith.modules.inventory.features.getStockItems
import io.modularmonolith.modules.inventory.features.getStockMovements
import io.modularmonolith.modules.inventory.features.receivePurchaseOrder
import io.modularmonolith.modules.inventory.features.restockItem

/** Stock levels, movements, reservations and purchase orders. */
class InventoryModule(services: ModuleServices) : AppModule("Inventory", "inventory", services) {
    private val clock = services.clock
    private val db = InventoryDb(services.database, outbox)
    private val queries = InventoryQueries(services.database)
    private val openingStock = DemoOpeningStock()

    init {
        domainEvents.on(OrderStockReservedHandler(services.eventBus))
        domainEvents.on(OrderStockRejectedHandler(services.eventBus))
        domainEvents.on(LowStockDetectedHandler(services.eventBus))

        inbox.subscribe(
            "inventory.product-published",
            ProductPublishedHandler(ProvisionStockItem(db, openingStock, clock)),
        )
        inbox.subscribe(
            "inventory.product-discontinued", ProductDiscontinuedHandler(MarkStockDiscontinued(db, clock)),
        )
        inbox.subscribe("inventory.order-placed", OrderPlacedHandler(ReserveOrderStock(db, clock)))
        inbox.subscribe(
            "inventory.order-cancellation-accepted", OrderCancellationAcceptedHandler(ReleaseOrderStock(db, clock)),
        )
        inbox.subscribe("inventory.shipment-dispatched", ShipmentDispatchedHandler(CommitDispatchedStock(db, clock)))
    }

    override fun mapEndpoints(routes: ApiRoutes) = with(routes) {
        getInventoryOverview(queries)
        getStockItems(queries)
        getStockByProduct(queries)
        restockItem(RestockItem(db, clock))
        adjustStock(AdjustStock(db, clock))
        getStockMovements(queries)
        getPurchaseOrders(queries)
        createPurchaseOrder(CreatePurchaseOrder(db, clock))
        receivePurchaseOrder(ReceivePurchaseOrder(db, clock))
        cancelPurchaseOrder(CancelPurchaseOrder(db, clock))
    }

    /** From now on the demo products get opening stock when they are published; the host calls it before seeding. */
    fun enableDemoOpeningStock() = openingStock.enable()
}
