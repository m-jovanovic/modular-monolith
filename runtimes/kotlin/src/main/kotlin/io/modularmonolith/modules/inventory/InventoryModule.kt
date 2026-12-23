package io.modularmonolith.modules.inventory

import io.modularmonolith.common.modules.AppModule
import io.modularmonolith.common.modules.ModuleServices
import io.modularmonolith.common.web.ApiRoutes

/** Stock levels, movements, reservations and purchase orders. */
class InventoryModule(services: ModuleServices) : AppModule("Inventory", "inventory", services) {
    override fun mapEndpoints(routes: ApiRoutes) = Unit

    /** From now on the demo products get opening stock when they are published; the host calls it before seeding. */
    fun enableDemoOpeningStock() = Unit
}
