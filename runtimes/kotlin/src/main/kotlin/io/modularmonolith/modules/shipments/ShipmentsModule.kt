package io.modularmonolith.modules.shipments

import io.modularmonolith.common.modules.AppModule
import io.modularmonolith.common.modules.ModuleServices
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.modules.shipments.database.ShipmentsDb
import io.modularmonolith.modules.shipments.database.ShipmentsQueries
import io.modularmonolith.modules.shipments.features.CancelShipmentByOrder
import io.modularmonolith.modules.shipments.features.ConfirmShipmentDelivery
import io.modularmonolith.modules.shipments.features.CreateShipmentForOrder
import io.modularmonolith.modules.shipments.features.DispatchShipment
import io.modularmonolith.modules.shipments.features.OrderCancellationAcceptedHandler
import io.modularmonolith.modules.shipments.features.PackShipment
import io.modularmonolith.modules.shipments.features.ShipmentDeliveredHandler
import io.modularmonolith.modules.shipments.features.ShipmentDispatchedHandler
import io.modularmonolith.modules.shipments.features.ShipmentFulfilmentStartedHandler
import io.modularmonolith.modules.shipments.features.StartShipmentPicking
import io.modularmonolith.modules.shipments.features.confirmShipmentDelivery
import io.modularmonolith.modules.shipments.features.dispatchShipment
import io.modularmonolith.modules.shipments.features.getShipmentById
import io.modularmonolith.modules.shipments.features.getShipments
import io.modularmonolith.modules.shipments.features.packShipment
import io.modularmonolith.modules.shipments.features.startShipmentPicking

/** Picking, packing, dispatch and delivery, and the decision whether an order can still be cancelled. */
class ShipmentsModule(services: ModuleServices) : AppModule("Shipments", "shipments", services) {
    private val clock = services.clock
    private val db = ShipmentsDb(services.database, outbox)
    private val queries = ShipmentsQueries(services.database)

    init {
        domainEvents.on(ShipmentFulfilmentStartedHandler(services.eventBus))
        domainEvents.on(ShipmentDispatchedHandler(services.eventBus))
        domainEvents.on(ShipmentDeliveredHandler(services.eventBus))
        domainEvents.on(OrderCancellationAcceptedHandler(services.eventBus))

        inbox.subscribe("shipments.order-stock-reserved", CreateShipmentForOrder(db, clock))
        inbox.subscribe("shipments.order-cancelled", CancelShipmentByOrder(db, clock))
    }

    override fun mapEndpoints(routes: ApiRoutes) = with(routes) {
        getShipments(queries)
        getShipmentById(queries)
        startShipmentPicking(StartShipmentPicking(db, clock))
        packShipment(PackShipment(db, clock))
        dispatchShipment(DispatchShipment(db, clock))
        confirmShipmentDelivery(ConfirmShipmentDelivery(db, clock))
    }
}
