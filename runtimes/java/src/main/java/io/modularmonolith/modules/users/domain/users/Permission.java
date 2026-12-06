package io.modularmonolith.modules.users.domain.users;

import java.util.List;

public final class Permission {
    public static final Permission GET_USER = new Permission("users:read");
    public static final Permission MODIFY_USER = new Permission("users:modify");
    public static final Permission READ_CATALOG = new Permission("catalog:read");
    public static final Permission MODIFY_CATALOG = new Permission("catalog:modify");
    public static final Permission READ_INVENTORY = new Permission("inventory:read");
    public static final Permission MODIFY_INVENTORY = new Permission("inventory:modify");
    public static final Permission READ_ORDERS = new Permission("orders:read");
    public static final Permission CREATE_ORDERS = new Permission("orders:create");
    public static final Permission MANAGE_ORDERS = new Permission("orders:manage");
    public static final Permission READ_SHIPMENTS = new Permission("shipments:read");
    public static final Permission MANAGE_SHIPMENTS = new Permission("shipments:manage");
    public static final Permission READ_SYSTEM = new Permission("system:read");
    public static final Permission MANAGE_SYSTEM = new Permission("system:manage");

    public static final List<Permission> ALL = List.of(
            GET_USER,
            MODIFY_USER,
            READ_CATALOG,
            MODIFY_CATALOG,
            READ_INVENTORY,
            MODIFY_INVENTORY,
            READ_ORDERS,
            CREATE_ORDERS,
            MANAGE_ORDERS,
            READ_SHIPMENTS,
            MANAGE_SHIPMENTS,
            READ_SYSTEM,
            MANAGE_SYSTEM);

    private final String code;

    private Permission(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }
}
