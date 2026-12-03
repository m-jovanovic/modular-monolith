package io.orbit.api;

import java.util.List;

public final class DemoPersonasCatalog {
    public record DemoPersona(
            String label,
            String role,
            String email,
            String password,
            String firstName,
            String lastName,
            String summary) {
    }

    public static final List<DemoPersona> ALL = List.of(
            new DemoPersona(
                    "Platform Admin",
                    "Admin",
                    "admin@orbit.io",
                    "Orbit!Admin123",
                    "Elena",
                    "Vance",
                    "Full access across Users, Catalog, Inventory, Orders, Shipments, and System telemetry."),
            new DemoPersona(
                    "Catalog Manager",
                    "CatalogManager",
                    "catalog@orbit.io",
                    "Orbit!Catalog123",
                    "Marcus",
                    "Chen",
                    "Manages categories, SKUs, pricing, and product lifecycle transitions."),
            new DemoPersona(
                    "Warehouse Operator",
                    "WarehouseOperator",
                    "warehouse@orbit.io",
                    "Orbit!Warehouse123",
                    "Sora",
                    "Takahashi",
                    "Manages warehouse stock, restocks, picking, packing, carrier dispatch, and delivery."),
            new DemoPersona(
                    "B2B Buyer",
                    "Customer",
                    "buyer@orbit.io",
                    "Orbit!Buyer123",
                    "Liam",
                    "O'Connor",
                    "Browses active SKUs, submits purchase orders, and tracks or cancels orders."));

    private DemoPersonasCatalog() {
    }
}
