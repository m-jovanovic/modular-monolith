package io.modularmonolith.api

import kotlinx.serialization.Serializable

/** A demo account. The password is public, so the accounts exist only in a seeded Development instance. */
@Serializable
data class DemoPersona(
    val label: String,
    val role: String,
    val email: String,
    val password: String,
    val firstName: String,
    val lastName: String,
    val summary: String,
)

/** The administrator comes first; clients rely on it. */
val DEMO_PERSONAS = listOf(
    DemoPersona(
        "Platform Admin", "Admin", "admin@example.com", "Demo!Admin123", "Elena", "Vance",
        "Full access across Users, Catalog, Inventory, Orders, Shipments, and System telemetry.",
    ),
    DemoPersona(
        "Catalog Manager", "CatalogManager", "catalog@example.com", "Demo!Catalog123", "Marcus", "Chen",
        "Manages categories, SKUs, pricing, and product lifecycle transitions.",
    ),
    DemoPersona(
        "Warehouse Operator", "WarehouseOperator", "warehouse@example.com", "Demo!Warehouse123", "Sora", "Takahashi",
        "Manages warehouse stock, restocks, picking, packing, carrier dispatch, and delivery.",
    ),
    DemoPersona(
        "B2B Buyer", "Customer", "buyer@example.com", "Demo!Buyer123", "Liam", "O'Connor",
        "Browses active SKUs, submits purchase orders, and tracks or cancels orders.",
    ),
)
