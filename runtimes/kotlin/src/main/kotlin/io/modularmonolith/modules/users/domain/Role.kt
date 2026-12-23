package io.modularmonolith.modules.users.domain

/** The seeded roles; the names are the values of `users.roles.name`. */
enum class Role {
    Admin, CatalogManager, WarehouseOperator, Customer;

    companion object {
        /** Exact and case-sensitive; null for a name that is not a role. */
        fun fromName(name: String): Role? = entries.firstOrNull { it.name == name }
    }
}
