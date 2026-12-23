package io.modularmonolith.modules.orders

import io.modularmonolith.common.modules.AppModule
import io.modularmonolith.common.modules.ModuleServices
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.modules.catalog.contracts.CatalogPublicApi

/** Orders from placement to delivery, and the names of the customers who place them. */
class OrdersModule(services: ModuleServices, private val catalog: CatalogPublicApi) :
    AppModule("Orders", "orders", services) {
    override fun mapEndpoints(routes: ApiRoutes) = Unit
}
