package io.modularmonolith.modules.shipments

import io.modularmonolith.common.modules.AppModule
import io.modularmonolith.common.modules.ModuleServices
import io.modularmonolith.common.web.ApiRoutes

/** Picking, packing, dispatch and delivery. */
class ShipmentsModule(services: ModuleServices) : AppModule("Shipments", "shipments", services) {
    override fun mapEndpoints(routes: ApiRoutes) = Unit
}
