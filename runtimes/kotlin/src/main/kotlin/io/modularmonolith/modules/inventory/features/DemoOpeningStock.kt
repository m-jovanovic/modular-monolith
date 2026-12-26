package io.modularmonolith.modules.inventory.features

/**
 * Opening stock for the demo catalog (conformance spec 4.3). Inventory owns stock levels, so it knows by SKU what the
 * warehouse holds when a demo product is first provisioned. Every other product starts empty.
 */
class DemoOpeningStock {
    data class Level(val quantity: Int, val reorderThreshold: Int)

    @Volatile
    private var enabled = false

    fun enable() {
        enabled = true
    }

    fun levelFor(sku: String): Level =
        LEVELS[sku.trim().uppercase()]?.takeIf { enabled } ?: Level(0, 0)

    private companion object {
        val LEVELS = mapOf(
            "SRV-BLADE-X2" to Level(18, 5),
            "GPU-MOD-H200" to Level(2, 3),
            "SW-TOR-400G" to Level(12, 4),
            "OPT-QSFP-DD" to Level(60, 15),
            "EDG-GW-PRO" to Level(24, 6),
            "EDG-NPU-MINI" to Level(15, 5),
        )
    }
}
