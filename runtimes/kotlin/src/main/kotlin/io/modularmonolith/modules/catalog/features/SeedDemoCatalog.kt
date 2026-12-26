package io.modularmonolith.modules.catalog.features

import io.modularmonolith.common.domain.Money
import io.modularmonolith.common.domain.Ok
import io.modularmonolith.common.domain.Result
import io.modularmonolith.modules.catalog.database.CatalogQueries
import org.slf4j.LoggerFactory
import kotlin.uuid.Uuid

/** Fills an empty catalog with the demo products (conformance spec 4.3), through the same use cases as the API. */
class SeedDemoCatalog(
    private val queries: CatalogQueries,
    private val createCategory: CreateCategory,
    private val createProduct: CreateProduct,
) {
    suspend fun handle() {
        if (queries.categories().isNotEmpty()) return
        log.info("Seeding the demo catalog.")
        category("compute-nodes", "Compute & Rack Nodes", "High-density rack servers and AI inference blade units.") {
            product(
                it, "SRV-BLADE-X2", "Rackmount Blade Server X2 (64-Core)",
                "Dual-socket 2U rackmount compute node with redundant NVMe bays.", "4250.00", 14_800,
            )
            product(
                it, "GPU-MOD-H200", "Tensor Accelerator Module 141GB",
                "High-bandwidth PCIe Gen5 inference accelerator card — scarce allocation.", "8900.00", 3_200,
            )
        }
        category(
            "optical-networking", "Optical Networking",
            "Top-of-rack switches, transceivers, and low-latency interconnects.",
        ) {
            product(
                it, "SW-TOR-400G", "32-Port 400GbE Top-of-Rack Switch",
                "Non-blocking L2/L3 spine-leaf optical switch with redundant PSUs.", "6100.00", 9_400,
            )
            product(
                it, "OPT-QSFP-DD", "400G QSFP-DD Optical Transceiver",
                "Single-mode 2km optical transceiver module for data center fabrics.", "390.00", 180,
            )
        }
        category(
            "industrial-edge", "Industrial Edge Gateways",
            "Ruggedized telemetry gateways and DIN-rail sensor controllers.",
        ) {
            product(
                it, "EDG-GW-PRO", "Rugged Industrial Telemetry Gateway",
                "IP67 fanless edge controller with dual LTE/5G uplink and Modbus/OPC-UA.", "1150.00", 2_100,
            )
            product(
                it, "EDG-NPU-MINI", "Compact Vision Edge Unit (Draft)",
                "Next-generation DIN-rail optical inspection unit awaiting final QA sign-off.", "780.00", 950,
                publish = false,
            )
        }
    }

    private suspend fun category(
        slug: String, name: String, description: String, addProducts: suspend (categoryId: Uuid) -> Unit,
    ) {
        val created = createCategory.handle(CreateCategory.Command(slug, name, description))
        if (created is Ok) addProducts(created.value) else logRefusal(slug, created)
    }

    private suspend fun product(
        categoryId: Uuid, sku: String, name: String, description: String, price: String, weightGrams: Int,
        publish: Boolean = true,
    ) {
        val created = createProduct.handle(
            CreateProduct.Command(categoryId, sku, name, description, Money.of(price), "USD", weightGrams, publish),
        )
        if (created !is Ok) logRefusal(sku, created)
    }

    /** Another instance that starts at the same time may have created it first. */
    private fun logRefusal(what: String, result: Result<*>) = log.warn("Demo data {} was not created: {}", what, result)

    private companion object {
        val log = LoggerFactory.getLogger(SeedDemoCatalog::class.java)
    }
}
