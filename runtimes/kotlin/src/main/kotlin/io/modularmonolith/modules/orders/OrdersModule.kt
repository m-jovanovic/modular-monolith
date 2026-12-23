package io.modularmonolith.modules.orders

import io.modularmonolith.common.modules.AppModule
import io.modularmonolith.common.modules.ModuleServices
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.modules.catalog.contracts.CatalogPublicApi
import io.modularmonolith.modules.orders.database.OrdersDb
import io.modularmonolith.modules.orders.database.OrdersQueries
import io.modularmonolith.modules.orders.features.CancelOrder
import io.modularmonolith.modules.orders.features.ConfirmOrderCancellation
import io.modularmonolith.modules.orders.features.ConfirmOrderStock
import io.modularmonolith.modules.orders.features.MarkOrderDelivered
import io.modularmonolith.modules.orders.features.MarkOrderFulfilmentStarted
import io.modularmonolith.modules.orders.features.MarkOrderShipped
import io.modularmonolith.modules.orders.features.OrderCancelledHandler
import io.modularmonolith.modules.orders.features.OrderPlacedHandler
import io.modularmonolith.modules.orders.features.PlaceOrder
import io.modularmonolith.modules.orders.features.RejectOrderStock
import io.modularmonolith.modules.orders.features.UpsertCustomer
import io.modularmonolith.modules.orders.features.UserProfileUpdatedHandler
import io.modularmonolith.modules.orders.features.UserRegisteredHandler
import io.modularmonolith.modules.orders.features.cancelOrder
import io.modularmonolith.modules.orders.features.getOrderById
import io.modularmonolith.modules.orders.features.getOrders
import io.modularmonolith.modules.orders.features.getOrdersOverview
import io.modularmonolith.modules.orders.features.placeOrder

/** Orders from placement to delivery, and the names of the customers who place them. */
class OrdersModule(services: ModuleServices, private val catalog: CatalogPublicApi) :
    AppModule("Orders", "orders", services) {
    private val clock = services.clock
    private val db = OrdersDb(services.database, outbox)
    private val queries = OrdersQueries(services.database)

    init {
        domainEvents.on(OrderPlacedHandler(services.eventBus))
        domainEvents.on(OrderCancelledHandler(services.eventBus))

        val upsertCustomer = UpsertCustomer(db, clock)
        inbox.subscribe("orders.user-registered", UserRegisteredHandler(upsertCustomer))
        inbox.subscribe("orders.user-profile-updated", UserProfileUpdatedHandler(upsertCustomer))
        inbox.subscribe("orders.order-stock-reserved", ConfirmOrderStock(db, clock))
        inbox.subscribe("orders.order-stock-rejected", RejectOrderStock(db, clock))
        inbox.subscribe("orders.order-cancellation-accepted", ConfirmOrderCancellation(db, clock))
        inbox.subscribe("orders.shipment-fulfilment-started", MarkOrderFulfilmentStarted(db, clock))
        inbox.subscribe("orders.shipment-dispatched", MarkOrderShipped(db, clock))
        inbox.subscribe("orders.shipment-delivered", MarkOrderDelivered(db, clock))
    }

    override fun mapEndpoints(routes: ApiRoutes) = with(routes) {
        placeOrder(PlaceOrder(db, catalog, clock))
        getOrders(queries)
        getOrdersOverview(queries)
        getOrderById(queries)
        cancelOrder(CancelOrder(db, clock))
    }
}
