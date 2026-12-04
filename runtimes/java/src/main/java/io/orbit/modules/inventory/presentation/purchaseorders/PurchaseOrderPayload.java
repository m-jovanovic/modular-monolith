package io.orbit.modules.inventory.presentation.purchaseorders;

import tools.jackson.databind.JsonNode;

final class PurchaseOrderPayload {
    private PurchaseOrderPayload() {
    }

    static int quantity(JsonNode value) {
        return value != null && value.isIntegralNumber() && value.canConvertToInt() ? value.intValue() : 0;
    }

    static String text(JsonNode value) {
        return value != null && value.isString() ? value.asString() : "";
    }
}
